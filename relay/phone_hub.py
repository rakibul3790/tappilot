"""Keeps the single live WebSocket to the phone and passes commands through it.

Rules: no queue (phone offline -> fail at once), one command at a time, every
command has an id and a deadline, late or unknown results are ignored, and a
command that times out is cancelled on the phone so it never runs later.
"""
import asyncio
import json
import logging
import time
import uuid

log = logging.getLogger("tappilot.hub")


class PhoneError(Exception):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code
        self.message = message


class _Pending:
    __slots__ = ("future", "conn", "deadline", "ai_id")

    def __init__(self, future, conn, deadline, ai_id):
        self.future = future
        self.conn = conn
        self.deadline = deadline
        self.ai_id = ai_id


class PhoneHub:
    def __init__(self, settings):
        self.settings = settings
        self.ws = None
        self.conn = 0
        self.connected_at = None
        self.dropped_at = None
        self.state = {}
        self.pending = {}
        self.approvals = {}
        self.busy = asyncio.Lock()
        self.rpc_handler = None  # async fn(method, params) -> dict

    @property
    def online(self):
        return self.ws is not None

    # ---------- connection life ----------
    async def attach(self, ws):
        old = self.ws
        self.conn += 1
        self.ws = ws
        self.connected_at = time.time()
        self.state = {}
        if old is not None:
            for fut in self.approvals.values():
                if not fut.done():
                    fut.set_result(None)
            self._fail_conn(self.conn - 1, "phone_offline", "The phone reconnected; the command was dropped.")
            try:
                await old.close(code=4000)
            except Exception:
                pass
        await self._send({"type": "welcome", "server_time": int(time.time() * 1000),
                          "app_name": self.settings.app_name, "mcp_url": self.settings.mcp_url})
        return self.conn

    def detach(self, conn):
        if conn != self.conn:
            return
        self.ws = None
        self.connected_at = None
        self.dropped_at = time.time()
        self.state = {}
        self._fail_conn(conn, "phone_offline", "The phone disconnected before answering.")
        for req_id, fut in list(self.approvals.items()):
            if not fut.done():
                fut.set_result(None)

    async def kick(self):
        ws, self.ws = self.ws, None
        if ws is not None:
            self.detach(self.conn)
            try:
                await ws.close(code=4001)
            except Exception:
                pass

    def _fail_conn(self, conn, code, message):
        for entry in list(self.pending.values()):
            if entry.conn == conn and not entry.future.done():
                entry.future.set_exception(PhoneError(code, message))

    async def _send(self, msg):
        ws = self.ws
        if ws is None:
            raise PhoneError("phone_offline", "The phone is offline.")
        await ws.send_text(json.dumps(msg, ensure_ascii=False))

    # ---------- messages from the phone ----------
    async def on_message(self, conn, text):
        if conn != self.conn:
            return
        try:
            msg = json.loads(text)
        except ValueError:
            return
        if not isinstance(msg, dict):
            return
        kind = msg.get("type")
        if kind == "result":
            entry = self.pending.get(str(msg.get("id")))
            if entry and entry.conn == conn and not entry.future.done():
                entry.future.set_result(msg)
        elif kind == "progress":
            entry = self.pending.get(str(msg.get("id")))
            if entry and msg.get("status") == "awaiting_approval":
                loop = asyncio.get_running_loop()
                entry.deadline = max(entry.deadline, loop.time() + self.settings.approval_timeout + 5)
            elif entry and msg.get("status") == "paused":
                # the user paused the AI or took control; the phone pings every few seconds
                loop = asyncio.get_running_loop()
                entry.deadline = max(entry.deadline, loop.time() + 20)
        elif kind == "state":
            self.state = {k: v for k, v in msg.items() if k != "type"}
        elif kind == "approve_ai_result":
            fut = self.approvals.get(str(msg.get("req_id")))
            if fut and not fut.done():
                fut.set_result({"allow": bool(msg.get("allow")), "name": str(msg.get("name") or "")[:60]})
        elif kind == "rpc":
            rid = msg.get("rid")
            try:
                if self.rpc_handler is None:
                    raise PhoneError("unavailable", "not ready")
                data = await self.rpc_handler(str(msg.get("method")), msg.get("params") or {})
                await self._send({"type": "rpc_result", "rid": rid, "ok": True, "data": data})
            except PhoneError as exc:
                await self._send({"type": "rpc_result", "rid": rid, "ok": False,
                                  "error": {"code": exc.code, "message": exc.message}})
        elif kind == "ping":
            await self._send({"type": "pong", "t": msg.get("t")})

    # ---------- commands to the phone ----------
    async def _wait_reconnect(self):
        # A phone that dropped a moment ago (network switch, screen off) usually comes
        # back within seconds. Wait a little instead of failing at once.
        wait = float(getattr(self.settings, "reconnect_wait", 0) or 0)
        if self.ws is not None or wait <= 0 or self.dropped_at is None:
            return
        if time.time() - self.dropped_at > 120:
            return
        end = time.time() + wait
        while self.ws is None and time.time() < end:
            await asyncio.sleep(0.1)

    async def command(self, tool, args, ai, timeout, authorized=None):
        await self._wait_reconnect()
        if self.ws is None:
            raise PhoneError("phone_offline", "The phone is offline. Ask the user to open the app and check the internet.")
        loop = asyncio.get_running_loop()
        start = loop.time()
        try:
            await asyncio.wait_for(self.busy.acquire(), timeout)
        except asyncio.TimeoutError:
            raise PhoneError("busy", "The phone is still working on an earlier command.")
        cmd_id = uuid.uuid4().hex
        try:
            if self.ws is None:
                raise PhoneError("phone_offline", "The phone went offline.")
            if authorized is not None and not authorized():
                raise PhoneError("unauthorized", "AI access was revoked.")
            remaining = max(1.0, timeout - (loop.time() - start))
            future = loop.create_future()
            entry = _Pending(future, self.conn, loop.time() + remaining, ai["id"])
            self.pending[cmd_id] = entry
            await self._send({"type": "cmd", "id": cmd_id, "tool": tool, "args": args,
                              "ai": {"id": ai["id"], "name": ai["name"]},
                              "sent_at": int(time.time() * 1000), "ttl_ms": int(remaining * 1000)})
            while True:
                left = entry.deadline - loop.time()
                if left <= 0:
                    try:
                        await self._send({"type": "cancel", "id": cmd_id})
                    except PhoneError:
                        pass
                    raise PhoneError("timeout", "The phone did not answer in time. The command was cancelled.")
                try:
                    return await asyncio.wait_for(asyncio.shield(future), left)
                except asyncio.TimeoutError:
                    continue  # deadline may have been extended by an approval popup
        except asyncio.CancelledError:
            entry = self.pending.get(cmd_id)
            if entry and entry.conn == self.conn and self.ws is not None:
                try:
                    await asyncio.wait_for(self._send({"type": "cancel", "id": cmd_id}), 2)
                except Exception:
                    pass
            raise
        finally:
            entry = self.pending.pop(cmd_id, None)
            if entry and not entry.future.done():
                entry.future.cancel()
            self.busy.release()

    async def cancel_ai(self, ai_id):
        for cmd_id, entry in list(self.pending.items()):
            if entry.ai_id == ai_id and entry.conn == self.conn and not entry.future.done():
                try:
                    await asyncio.wait_for(self._send({"type": "cancel", "id": cmd_id}), 2)
                except Exception:
                    pass
                if not entry.future.done():
                    entry.future.set_exception(PhoneError("unauthorized", "AI access was revoked."))

    async def ask_ai_approval(self, req_id, name, client_host, timeout=75):
        """Shows 'Allow <name>?' on the phone. Returns {'allow','name'} or None."""
        loop = asyncio.get_running_loop()
        fut = loop.create_future()
        self.approvals[req_id] = fut
        try:
            await self._send({"type": "approve_ai", "req_id": req_id, "name": name,
                              "client_host": client_host, "ttl_ms": int((timeout - 5) * 1000)})
            return await asyncio.wait_for(fut, timeout)
        except (PhoneError, asyncio.TimeoutError):
            return None
        finally:
            self.approvals.pop(req_id, None)

