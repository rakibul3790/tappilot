"""End-to-end tests: a real uvicorn server, a fake phone over WebSocket, and an MCP client over HTTP.

Run:  python -m pytest -q test_relay.py
"""
import base64
import hashlib
import json
import os
import re
import secrets
import socket
import sqlite3
import tempfile
import threading
import time
from urllib.parse import parse_qs, urlparse

os.environ["TAPPILOT_NO_AUTOAPP"] = "1"

import httpx
import pytest
import uvicorn
from websockets.sync.client import connect as ws_connect

from app import create_app
from config import Settings


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


class Server:
    def __init__(self, fetcher=None, **over):
        self.port = free_port()
        self.base = f"http://127.0.0.1:{self.port}"
        self.dir = tempfile.mkdtemp()
        opts = dict(public_url=self.base, data_dir=self.dir, cmd_timeout=3, approval_timeout=4, rate_per_min=600, reconnect_wait=0)
        opts.update(over)
        self.settings = Settings(**opts)
        self.app = create_app(self.settings, fetcher=fetcher)
        cfg = uvicorn.Config(self.app, host="127.0.0.1", port=self.port, log_level="warning")
        self.server = uvicorn.Server(cfg)
        self.thread = threading.Thread(target=self.server.run, daemon=True)
        self.thread.start()
        for _ in range(100):
            try:
                httpx.get(self.base + "/healthz", timeout=0.5)
                return
            except httpx.HTTPError:
                time.sleep(0.05)
        raise RuntimeError("server did not start")

    def stop(self):
        self.server.should_exit = True
        self.thread.join(5)

    @property
    def store(self):
        return self.app.state.store


class FakePhone:
    """Answers commands like the Android app would."""

    def __init__(self, server, token, approve_ai=True, handler=None):
        self.server, self.token = server, token
        self.approve_ai = approve_ai
        self.handler = handler or (lambda m: {"ok": True, "data": {"echo": m["tool"], "args": m["args"]}})
        self.seen, self.rpc_results, self.cancels = [], {}, []
        self.ws = ws_connect(legacy=True, uri=server.base.replace("http", "ws") + "/phone/ws",
                             additional_headers={"Authorization": "Bearer " + token})
        self.welcome = json.loads(self.ws.recv(timeout=3))
        self.alive = True
        self.thread = threading.Thread(target=self.loop, daemon=True)
        self.thread.start()

    def loop(self):
        try:
            while self.alive:
                msg = json.loads(self.ws.recv())
                t = msg["type"]
                if t == "cmd":
                    self.seen.append(msg)
                    out = self.handler(msg)
                    if out is not None:
                        out.update(type="result", id=msg["id"])
                        self.ws.send(json.dumps(out))
                elif t == "approve_ai":
                    self.ws.send(json.dumps({"type": "approve_ai_result", "req_id": msg["req_id"],
                                             "allow": self.approve_ai, "name": "My Claude"}))
                elif t == "rpc_result":
                    self.rpc_results[msg["rid"]] = msg
                elif t == "cancel":
                    self.cancels.append(msg["id"])
        except Exception:
            pass

    def send(self, obj):
        self.ws.send(json.dumps(obj))

    def rpc(self, method, params=None):
        rid = secrets.token_hex(4)
        self.send({"type": "rpc", "rid": rid, "method": method, "params": params or {}})
        for _ in range(100):
            if rid in self.rpc_results:
                return self.rpc_results[rid]
            time.sleep(0.03)
        raise AssertionError("no rpc result")

    def close(self):
        self.alive = False
        self.ws.close()


@pytest.fixture
def srv():
    s = Server()
    yield s
    s.stop()


def pair(srv):
    code, _ = srv.store.new_code("phone")
    r = httpx.post(srv.base + "/phone/pair", json={"code": code, "device_name": "S24"})
    assert r.status_code == 200, r.text
    return r.json()["token"]


def mcp(srv, token, method, params=None, mid=1):
    body = {"jsonrpc": "2.0", "id": mid, "method": method}
    if params is not None:
        body["params"] = params
    return httpx.post(srv.base + "/mcp", json=body, headers={"Authorization": "Bearer " + token,
                                                            "Accept": "application/json, text/event-stream"}, timeout=20)


def key_for(phone, name="Muse"):
    res = phone.rpc("create_key", {"name": name})
    assert res["ok"]
    return res["data"]["key"]


def pkce():
    verifier = secrets.token_urlsafe(48)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    return verifier, challenge


def oauth_signin(srv, phone, redirect="https://claude.ai/api/mcp/auth_callback"):
    reg = httpx.post(srv.base + "/register", json={"client_name": "Claude", "redirect_uris": [redirect]})
    assert reg.status_code == 201
    client_id = reg.json()["client_id"]
    verifier, challenge = pkce()
    r = httpx.get(srv.base + "/authorize", params={
        "response_type": "code", "client_id": client_id, "redirect_uri": redirect, "state": "xyz",
        "code_challenge": challenge, "code_challenge_method": "S256", "resource": srv.base + "/mcp"})
    assert r.status_code == 200 and "Connect Claude" in r.text
    req = re.search(r"name=req value='([^']+)'", r.text).group(1)
    code = phone.rpc("new_ai_code")["data"]["code"]
    r = httpx.post(srv.base + "/authorize", data={"req": req, "code": code})
    assert "Check your phone" in r.text
    status = {}
    for _ in range(100):
        status = httpx.get(srv.base + "/authorize/status", params={"req": req}).json()
        if "redirect" in status:
            break
        time.sleep(0.05)
    return client_id, verifier, status


# ------------------------------------------------------------------ tests

def test_health_and_unauth(srv):
    assert httpx.get(srv.base + "/healthz").json()["ok"] is True
    r = httpx.post(srv.base + "/mcp", json={"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
    assert r.status_code == 401
    assert "resource_metadata=" in r.headers["www-authenticate"]
    meta = httpx.get(srv.base + "/.well-known/oauth-protected-resource/mcp").json()
    assert meta["resource"] == srv.base + "/mcp" and meta["authorization_servers"] == [srv.base]
    asm = httpx.get(srv.base + "/.well-known/oauth-authorization-server").json()
    assert asm["code_challenge_methods_supported"] == ["S256"] and asm["registration_endpoint"].endswith("/register")
    assert httpx.get(srv.base + "/mcp").status_code == 405


def test_pairing_code_one_time_and_wrong(srv):
    code, _ = srv.store.new_code("phone")
    assert httpx.post(srv.base + "/phone/pair", json={"code": "000000" if code != "000000" else "111111"}).status_code == 400
    assert httpx.post(srv.base + "/phone/pair", json={"code": code}).status_code == 200
    assert httpx.post(srv.base + "/phone/pair", json={"code": code}).status_code in (400, 429)


def test_bad_phone_token_rejected(srv):
    pair(srv)
    with pytest.raises(Exception):
        FakePhone(srv, "tpd_wrong")


def test_no_plain_secrets_in_db(srv):
    token = pair(srv)
    phone = FakePhone(srv, token)
    key = key_for(phone)
    db = open(srv.settings.db_path, "rb").read() + b"".join(
        open(os.path.join(srv.dir, f), "rb").read() for f in os.listdir(srv.dir) if f.endswith("-wal"))
    assert token.encode() not in db and key.encode() not in db
    phone.close()


def test_mcp_initialize_list_and_call_with_key(srv):
    phone = FakePhone(srv, pair(srv))
    key = key_for(phone)
    init = mcp(srv, key, "initialize", {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "t", "version": "1"}}).json()
    assert init["result"]["protocolVersion"] == "2025-06-18"
    assert init["result"]["serverInfo"]["name"] == "TapPilot"
    note = httpx.post(srv.base + "/mcp", json={"jsonrpc": "2.0", "method": "notifications/initialized"},
                      headers={"Authorization": "Bearer " + key})
    assert note.status_code == 202
    tools = {t["name"] for t in mcp(srv, key, "tools/list").json()["result"]["tools"]}
    assert {"device_status", "screenshot", "get_screen", "tap", "tap_text", "type_text", "press_key",
            "open_app", "swipe", "scroll", "list_apps", "long_press", "open_url", "wait_for_text"} <= tools
    res = mcp(srv, key, "tools/call", {"name": "tap_text", "arguments": {"text": "Send", "intent": "test"}}).json()["result"]
    assert res["isError"] is False
    assert json.loads(res["content"][0]["text"])["echo"] == "tap_text"
    assert phone.seen[-1]["ai"]["name"] == "Muse" and phone.seen[-1]["ttl_ms"] > 0
    phone.close()


def test_x_header_key_works(srv):
    phone = FakePhone(srv, pair(srv))
    key = key_for(phone)
    r = httpx.post(srv.base + "/mcp", json={"jsonrpc": "2.0", "id": 1, "method": "ping"}, headers={"X-TapPilot-Key": key})
    assert r.json()["result"] == {}
    phone.close()


def test_bad_arguments_rejected_before_phone(srv):
    phone = FakePhone(srv, pair(srv))
    key = key_for(phone)
    r = mcp(srv, key, "tools/call", {"name": "press_key", "arguments": {"key": "power"}}).json()["result"]
    assert r["isError"] and "bad_arguments" in r["content"][0]["text"]
    r = mcp(srv, key, "tools/call", {"name": "nope", "arguments": {}}).json()["result"]
    assert r["isError"]
    assert not phone.seen
    phone.close()


def test_image_result(srv):
    def handler(m):
        return {"ok": True, "data": {"width": 540, "height": 1170}, "image_b64": "aGVsbG8=", "mime": "image/jpeg"}
    phone = FakePhone(srv, pair(srv), handler=handler)
    key = key_for(phone)
    res = mcp(srv, key, "tools/call", {"name": "screenshot", "arguments": {}}).json()["result"]
    assert res["content"][1] == {"type": "image", "data": "aGVsbG8=", "mimeType": "image/jpeg"}
    phone.close()


def test_phone_offline_is_clear_and_fast(srv):
    phone = FakePhone(srv, pair(srv))
    key = key_for(phone)
    phone.close()
    time.sleep(0.3)
    t = time.time()
    res = mcp(srv, key, "tools/call", {"name": "tap", "arguments": {"element_id": "e1"}}).json()["result"]
    assert res["isError"] and res["content"][0]["text"].startswith("phone_offline")
    assert time.time() - t < 1.5
    st = mcp(srv, key, "tools/call", {"name": "device_status", "arguments": {}}).json()["result"]
    assert json.loads(st["content"][0]["text"])["online"] is False


def test_phone_errors_pass_through(srv):
    phone = FakePhone(srv, pair(srv), handler=lambda m: {"ok": False, "error": {"code": "phone_locked", "message": "The phone is locked."}})
    key = key_for(phone)
    res = mcp(srv, key, "tools/call", {"name": "get_screen", "arguments": {}}).json()["result"]
    assert res["isError"] and res["content"][0]["text"] == "phone_locked: The phone is locked."
    phone.close()


def test_timeout_cancels_and_late_result_ignored(srv):
    holder = {}

    def handler(m):
        holder["id"] = m["id"]
        return None  # never answer
    phone = FakePhone(srv, pair(srv), handler=handler)
    key = key_for(phone)
    t = time.time()
    res = mcp(srv, key, "tools/call", {"name": "tap", "arguments": {"element_id": "e1"}}).json()["result"]
    assert res["content"][0]["text"].startswith("timeout")
    assert 2.5 < time.time() - t < 6
    time.sleep(0.2)
    assert holder["id"] in phone.cancels
    phone.send({"type": "result", "id": holder["id"], "ok": True, "data": {}})  # late: must be ignored
    phone.handler = lambda m: {"ok": True, "data": {"n": 2}}
    res = mcp(srv, key, "tools/call", {"name": "tap", "arguments": {"element_id": "e2"}}).json()["result"]
    assert json.loads(res["content"][0]["text"]) == {"n": 2}
    phone.close()


def test_approval_progress_extends_deadline(srv):
    def handler(m):
        phone.send({"type": "progress", "id": m["id"], "status": "awaiting_approval"})
        def later():
            time.sleep(4)  # longer than cmd_timeout=3
            phone.send({"type": "result", "id": m["id"], "ok": False, "error": {"code": "denied", "message": "The user denied it."}})
        threading.Thread(target=later, daemon=True).start()
        return None
    phone = FakePhone(srv, pair(srv), handler=handler)
    key = key_for(phone)
    res = mcp(srv, key, "tools/call", {"name": "tap_text", "arguments": {"text": "Send", "important": True}}).json()["result"]
    assert res["content"][0]["text"].startswith("denied")
    phone.close()


def test_paused_progress_extends_deadline(srv):
    def handler(m):
        phone.send({"type": "progress", "id": m["id"], "status": "paused"})
        def later():
            time.sleep(4)  # longer than cmd_timeout=3
            phone.send({"type": "result", "id": m["id"], "ok": False,
                        "error": {"code": "paused_by_user", "message": "The user paused you."}})
        threading.Thread(target=later, daemon=True).start()
        return None
    phone = FakePhone(srv, pair(srv), handler=handler)
    key = key_for(phone)
    res = mcp(srv, key, "tools/call", {"name": "tap", "arguments": {"element_id": "e1"}}).json()["result"]
    assert res["content"][0]["text"].startswith("paused_by_user")
    phone.close()


def test_finish_task_goes_to_phone(srv):
    phone = FakePhone(srv, pair(srv), handler=lambda m: {"ok": True, "data": {"finished": True, "returned_to": "Claude"}})
    key = key_for(phone)
    tools = {t["name"]: t for t in mcp(srv, key, "tools/list").json()["result"]["tools"]}
    assert "finish_task" in tools
    init = mcp(srv, key, "initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                                       "clientInfo": {"name": "t", "version": "1"}}).json()
    assert "finish_task" in init["result"]["instructions"]
    res = mcp(srv, key, "tools/call", {"name": "finish_task", "arguments": {"summary": "Sent the message"}}).json()["result"]
    assert json.loads(res["content"][0]["text"])["returned_to"] == "Claude"
    assert phone.seen[-1]["tool"] == "finish_task" and phone.seen[-1]["args"]["summary"] == "Sent the message"
    phone.close()


def test_unique_command_ids(srv):
    phone = FakePhone(srv, pair(srv))
    key = key_for(phone)
    for i in range(5):
        mcp(srv, key, "tools/call", {"name": "tap", "arguments": {"element_id": f"e{i}"}}, mid=i)
    ids = [m["id"] for m in phone.seen]
    assert len(ids) == len(set(ids)) == 5
    phone.close()


def test_oauth_full_flow_and_refresh_and_revoke(srv):
    phone = FakePhone(srv, pair(srv))
    redirect = "https://claude.ai/api/mcp/auth_callback"
    client_id, verifier, status = oauth_signin(srv, phone, redirect)
    assert status["state"] == "approved"
    q = parse_qs(urlparse(status["redirect"]).query)
    assert q["state"] == ["xyz"] and status["redirect"].startswith(redirect)
    code = q["code"][0]
    bad = httpx.post(srv.base + "/token", data={"grant_type": "authorization_code", "code": code, "client_id": client_id,
                                                "redirect_uri": redirect, "code_verifier": "x" * 50})
    assert bad.status_code == 400  # wrong verifier burns the code and the grant
    client_id, verifier, status = oauth_signin(srv, phone, redirect)
    code = parse_qs(urlparse(status["redirect"]).query)["code"][0]
    tok = httpx.post(srv.base + "/token", data={"grant_type": "authorization_code", "code": code, "client_id": client_id,
                                                "redirect_uri": redirect, "code_verifier": verifier}).json()
    access, refresh = tok["access_token"], tok["refresh_token"]
    again = httpx.post(srv.base + "/token", data={"grant_type": "authorization_code", "code": code, "client_id": client_id,
                                                  "redirect_uri": redirect, "code_verifier": verifier})
    assert again.status_code == 400  # code is single use
    assert mcp(srv, access, "ping").json()["result"] == {}
    tok2 = httpx.post(srv.base + "/token", data={"grant_type": "refresh_token", "refresh_token": refresh, "client_id": client_id}).json()
    assert "access_token" in tok2
    reuse = httpx.post(srv.base + "/token", data={"grant_type": "refresh_token", "refresh_token": refresh, "client_id": client_id})
    assert reuse.status_code == 400  # refresh tokens rotate
    ais = phone.rpc("list_ais")["data"]["ais"]
    mine = [a for a in ais if a["name"] == "My Claude"]
    assert mine
    assert phone.rpc("revoke_ai", {"id": mine[0]["id"]})["data"]["revoked"] is True
    assert mcp(srv, tok2["access_token"], "ping").status_code == 401
    r = httpx.post(srv.base + "/token", data={"grant_type": "refresh_token", "refresh_token": tok2["refresh_token"], "client_id": client_id})
    assert r.status_code == 400
    phone.close()


def test_oauth_phone_deny(srv):
    phone = FakePhone(srv, pair(srv), approve_ai=False)
    _, _, status = oauth_signin(srv, phone)
    assert status["state"] == "denied" and "error=access_denied" in status["redirect"]
    phone.close()


def test_oauth_wrong_code_limits(srv):
    phone = FakePhone(srv, pair(srv))
    redirect = "https://claude.ai/api/mcp/auth_callback"
    client_id = httpx.post(srv.base + "/register", json={"client_name": "X", "redirect_uris": [redirect]}).json()["client_id"]
    _, ch = pkce()
    r = httpx.get(srv.base + "/authorize", params={"response_type": "code", "client_id": client_id, "redirect_uri": redirect,
                                                   "code_challenge": ch, "code_challenge_method": "S256"})
    req = re.search(r"name=req value='([^']+)'", r.text).group(1)
    real = phone.rpc("new_ai_code")["data"]["code"]
    wrong = "123456" if real != "123456" else "654321"
    for _ in range(4):
        assert "wrong or expired" in httpx.post(srv.base + "/authorize", data={"req": req, "code": wrong}).text
    assert "Too many wrong codes" in httpx.post(srv.base + "/authorize", data={"req": req, "code": wrong}).text
    phone.close()


def test_authorize_rejects_bad_redirect_and_no_pkce(srv):
    good = "https://claude.ai/cb"
    assert httpx.post(srv.base + "/register", json={"redirect_uris": ["http://evil.example/cb"]}).status_code == 400
    assert httpx.post(srv.base + "/register", json={"redirect_uris": ["javascript:alert(1)"]}).status_code == 400
    cid = httpx.post(srv.base + "/register", json={"redirect_uris": [good, "http://localhost:3333/cb"]}).json()["client_id"]
    r = httpx.get(srv.base + "/authorize", params={"response_type": "code", "client_id": cid, "redirect_uri": "https://other.example/cb",
                                                   "code_challenge": "abc", "code_challenge_method": "S256"})
    assert "Wrong return address" in r.text
    r = httpx.get(srv.base + "/authorize", params={"response_type": "code", "client_id": cid, "redirect_uri": good, "state": "s"})
    assert r.status_code == 302 and "error=invalid_request" in r.headers["location"]


def test_cimd_client(srv):
    s = Server(fetcher=None)
    s.stop()

    async def fetcher(url):
        return {"client_id": url, "client_name": "Claude", "redirect_uris": ["https://claude.ai/api/mcp/auth_callback"]}
    s2 = Server(fetcher=fetcher)
    try:
        _, ch = pkce()
        r = httpx.get(s2.base + "/authorize", params={"response_type": "code", "client_id": "https://claude.ai/oauth/mcp-oauth-client-metadata",
                                                      "redirect_uri": "https://claude.ai/api/mcp/auth_callback",
                                                      "code_challenge": ch, "code_challenge_method": "S256"})
        assert "Connect Claude" in r.text
    finally:
        s2.stop()


def test_cimd_mismatch_rejected():
    async def fetcher(url):
        return {"client_id": "https://evil.example/x", "redirect_uris": ["https://evil.example/cb"]}
    s = Server(fetcher=fetcher)
    try:
        r = httpx.get(s.base + "/authorize", params={"response_type": "code", "client_id": "https://claude.ai/meta",
                                                     "redirect_uri": "https://evil.example/cb", "code_challenge": "a",
                                                     "code_challenge_method": "S256"})
        assert "Unknown app" in r.text
    finally:
        s.stop()


def test_rate_limit():
    s = Server(rate_per_min=60)
    try:
        phone = FakePhone(s, pair(s))
        key = key_for(phone)
        results = [mcp(s, key, "tools/call", {"name": "tap", "arguments": {"element_id": "e1"}}, mid=i).json()["result"] for i in range(14)]
        assert any(r["isError"] and "rate_limited" in r["content"][0]["text"] for r in results)
        phone.close()
    finally:
        s.stop()


def test_repair_kicks_old_phone_and_unpair(srv):
    phone = FakePhone(srv, pair(srv))
    key = key_for(phone)
    token2 = pair(srv)
    time.sleep(0.3)
    res = mcp(srv, key, "tools/call", {"name": "tap", "arguments": {"element_id": "e1"}}).json()["result"]
    assert res["content"][0]["text"].startswith("phone_offline")
    with pytest.raises(Exception):
        FakePhone(srv, phone.token)
    phone2 = FakePhone(srv, token2)
    assert phone2.rpc("unpair")["data"]["ok"]
    assert srv.store.device() is None


def test_rate_limited_registration(srv):
    codes = [httpx.post(srv.base + "/register", json={"redirect_uris": ["https://a.example/cb"]}).status_code for _ in range(8)]
    assert 429 in codes


def test_action_tools_accept_next_step():
    from mcp_server import TOOL_BY_NAME, _check_args
    schema = TOOL_BY_NAME["tap"]["inputSchema"]
    assert _check_args(schema, {"element_id": "e1", "next_step": "Type the title"}) is None
    assert _check_args(schema, {"element_id": "e1", "next_step": 3}) is not None


MUSE_ID = "125063"
MUSE_CB = "https://agent.meta.ai/api/hatch/oauth/callback"


def test_fixed_client_needs_owner_add_and_exact_redirect(srv, tmp_path, monkeypatch):
    import cli
    from oauth import static_client_ok
    _, ch = pkce()
    q = {"response_type": "code", "client_id": MUSE_ID, "redirect_uri": MUSE_CB,
         "code_challenge": ch, "code_challenge_method": "S256", "state": "s1"}
    assert "Unknown app" in httpx.get(srv.base + "/authorize", params=q).text
    # owner adds it with the CLI (same database file)
    monkeypatch.setenv("TAPPILOT_DATA_DIR", srv.settings.data_dir)
    monkeypatch.setenv("TAPPILOT_ENV_FILE", str(tmp_path / "none.env"))
    assert cli.main(["cli.py", "add-client", MUSE_ID, MUSE_CB, "Muse"]) == 0
    assert srv.store.client(MUSE_ID)["kind"] == "static"
    r = httpx.get(srv.base + "/authorize", params=q)
    assert r.status_code == 200 and "Connect Muse" in r.text
    for bad in ("https://agent.meta.ai/api/hatch/oauth/callback/x", "https://agent.meta.ai.evil.com/api/hatch/oauth/callback",
                "https://evil.example/cb", MUSE_CB + "?x=1", "http://agent.meta.ai/api/hatch/oauth/callback"):
        assert "Wrong return address" in httpx.get(srv.base + "/authorize", params={**q, "redirect_uri": bad}).text
    assert httpx.get(srv.base + "/authorize", params={**q, "code_challenge_method": ""}).status_code == 302
    # bad input to add-client
    assert not static_client_ok("https://x.example/c", [MUSE_CB])
    assert not static_client_ok("tpcl_abc", [MUSE_CB])
    assert not static_client_ok("bad id", [MUSE_CB])
    assert not static_client_ok(MUSE_ID, ["http://agent.meta.ai/cb"])
    assert not static_client_ok(MUSE_ID, ["myapp://cb"])
    assert not static_client_ok(MUSE_ID, ["https://u:p@agent.meta.ai/cb"])
    assert cli.main(["cli.py", "add-client", "bad id", MUSE_CB]) == 1
    # a dynamic client's id can't be taken over
    dyn = httpx.post(srv.base + "/register", json={"redirect_uris": ["https://claude.ai/cb"]}).json()["client_id"]
    assert cli.main(["cli.py", "add-client", dyn, MUSE_CB]) == 1
    assert cli.main(["cli.py", "remove-client", MUSE_ID]) == 0
    assert "Unknown app" in httpx.get(srv.base + "/authorize", params=q).text


def test_fixed_client_full_signin_with_basic_auth(srv, tmp_path, monkeypatch):
    import cli
    monkeypatch.setenv("TAPPILOT_DATA_DIR", srv.settings.data_dir)
    monkeypatch.setenv("TAPPILOT_ENV_FILE", str(tmp_path / "none.env"))
    assert cli.main(["cli.py", "add-client", MUSE_ID, MUSE_CB, "Muse"]) == 0
    phone = FakePhone(srv, pair(srv))
    verifier, challenge = pkce()
    r = httpx.get(srv.base + "/authorize", params={
        "response_type": "code", "client_id": MUSE_ID, "redirect_uri": MUSE_CB, "state": "m1",
        "code_challenge": challenge, "code_challenge_method": "S256"})
    req = re.search(r"name=req value='([^']+)'", r.text).group(1)
    code = phone.rpc("new_ai_code")["data"]["code"]
    assert "Check your phone" in httpx.post(srv.base + "/authorize", data={"req": req, "code": code}).text
    status = {}
    for _ in range(100):
        status = httpx.get(srv.base + "/authorize/status", params={"req": req}).json()
        if "redirect" in status:
            break
        time.sleep(0.05)
    assert status["state"] == "approved" and status["redirect"].startswith(MUSE_CB + "?")
    auth_code = parse_qs(urlparse(status["redirect"]).query)["code"][0]
    basic = "Basic " + base64.b64encode((MUSE_ID + ":anything").encode()).decode()
    # mismatched ids between header and form are refused
    bad = httpx.post(srv.base + "/token", headers={"Authorization": basic},
                     data={"grant_type": "authorization_code", "code": auth_code, "client_id": "999",
                           "redirect_uri": MUSE_CB, "code_verifier": verifier})
    assert bad.status_code == 401
    tok = httpx.post(srv.base + "/token", headers={"Authorization": basic},
                     data={"grant_type": "authorization_code", "code": auth_code,
                           "redirect_uri": MUSE_CB, "code_verifier": verifier})
    assert tok.status_code == 200, tok.text
    assert mcp(srv, tok.json()["access_token"], "ping").json()["result"] == {}
    ref = httpx.post(srv.base + "/token", data={"grant_type": "refresh_token", "client_id": MUSE_ID,
                                                "refresh_token": tok.json()["refresh_token"]})
    assert ref.status_code == 200
    phone.close()


def test_timing_log_and_cli(srv, tmp_path, monkeypatch, capsys):
    import cli
    import timings
    calls = {"n": 0}

    def handler(m):
        calls["n"] += 1
        if m["tool"] == "get_screen":
            return {"ok": False, "error": {"code": "phone_locked", "message": "locked"}}
        out = {"ok": True, "data": {"secret_text": "do not log me"}}
        if calls["n"] % 2:
            out["took_ms"] = 12  # new app sends its own time; old app does not
        return out

    phone = FakePhone(srv, pair(srv), handler=handler)
    key = key_for(phone)
    for _ in range(3):
        mcp(srv, key, "tools/call", {"name": "tap_text", "arguments": {"text": "Send", "intent": "x"}})
    mcp(srv, key, "tools/call", {"name": "get_screen", "arguments": {}})
    phone.close()
    path = os.path.join(srv.settings.data_dir, timings.FILE)
    text = open(path).read()
    assert "do not log me" not in text and "Send" not in text and key not in text
    s = timings.summary(srv.settings.data_dir)
    assert s["tap_text"]["n"] == 3 and s["tap_text"]["ok"] == 3 and s["tap_text"]["phone_median"] == 12
    assert s["get_screen"]["ok"] == 0
    monkeypatch.setenv("TAPPILOT_DATA_DIR", srv.settings.data_dir)
    monkeypatch.setenv("TAPPILOT_ENV_FILE", str(tmp_path / "none.env"))
    assert cli.main(["cli.py", "timing"]) == 0
    out = capsys.readouterr().out
    assert "tap_text" in out and "get_screen" in out


def test_timing_file_stays_small(tmp_path):
    import timings
    monkey_max = timings.MAX_BYTES
    timings.MAX_BYTES = 2000
    try:
        for i in range(400):
            timings.record(str(tmp_path), "tap", "ok", i)
        assert os.path.getsize(tmp_path / timings.FILE) <= 2100
        timings.record(str(tmp_path / "missing_dir"), "tap", "ok", 1)  # never raises
    finally:
        timings.MAX_BYTES = monkey_max


def test_version_comes_from_version_file():
    import config
    root = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "VERSION")
    if os.path.exists(root):
        assert config.VERSION == open(root).read().strip()
    assert config.VERSION.count(".") == 2


def test_new_v15_tools_listed_with_tiers():
    from mcp_server import TOOLS, TOOL_BY_NAME
    for name in ("run_steps", "wake_phone", "lock_phone", "keep_screen_on"):
        assert name in TOOL_BY_NAME
    assert all(t.get("tier") for t in TOOLS)
    modes = TOOL_BY_NAME["get_screen"]["inputSchema"]["properties"]["mode"]["enum"]
    assert set(modes) == {"compact", "full"}


def test_run_steps_checks_every_step():
    from mcp_server import TOOL_BY_NAME, _check_args
    schema = TOOL_BY_NAME["run_steps"]["inputSchema"]
    ok = {"steps": [{"tool": "tap", "args": {"element_id": "e1"}}, {"tool": "press_key", "args": {"key": "back"}}]}
    assert _check_args(schema, ok) is None
    assert _check_args(schema, {"steps": []}) is not None
    assert _check_args(schema, {"steps": [{"tool": "tap", "args": {"element_id": "e1"}}] * 11}) is not None
    assert _check_args(schema, {"steps": [{"tool": "screenshot", "args": {}}]}) is not None
    assert _check_args(schema, {"steps": [{"tool": "press_key", "args": {"key": "power"}}]}) is not None
    assert _check_args(schema, {"steps": [{"tool": "tap", "args": {"element_id": 5}}]}) is not None


def test_run_steps_goes_to_phone_as_one_command(srv):
    phone = FakePhone(srv, pair(srv))
    key = key_for(phone)
    steps = [{"tool": "tap", "args": {"element_id": "e1"}}, {"tool": "press_key", "args": {"key": "back"}}]
    res = mcp(srv, key, "tools/call", {"name": "run_steps", "arguments": {"steps": steps, "intent": "t"}}).json()["result"]
    assert res["isError"] is False
    assert phone.seen[-1]["tool"] == "run_steps" and len(phone.seen[-1]["args"]["steps"]) == 2
    assert phone.seen[-1]["ttl_ms"] > 3000
    res = mcp(srv, key, "tools/call", {"name": "wake_phone", "arguments": {"wait_unlock_s": 5}}).json()["result"]
    assert res["isError"] is False and phone.seen[-1]["tool"] == "wake_phone"
    phone.close()


def test_short_reconnect_wait():
    s = Server(reconnect_wait=1)
    try:
        phone = FakePhone(s, pair(s))
        key = key_for(phone)
        phone.close()
        time.sleep(0.3)
        t = time.time()
        res = mcp(s, key, "tools/call", {"name": "tap", "arguments": {"element_id": "e1"}}).json()["result"]
        took = time.time() - t
        assert res["isError"] and res["content"][0]["text"].startswith("phone_offline")
        assert 0.8 < took < 3
    finally:
        s.stop()


def test_phone_back_during_reconnect_wait_gets_command():
    s = Server(reconnect_wait=5)
    try:
        token = pair(s)
        phone = FakePhone(s, token)
        key = key_for(phone)
        phone.close()
        time.sleep(0.3)
        box = {}

        def back():
            time.sleep(0.8)
            box["p"] = FakePhone(s, token)

        threading.Thread(target=back, daemon=True).start()
        res = mcp(s, key, "tools/call", {"name": "tap", "arguments": {"element_id": "e1"}}).json()["result"]
        assert res["isError"] is False
        box["p"].close()
    finally:
        s.stop()


def test_v16_data_tools_listed_with_tiers():
    from mcp_server import TOOL_BY_NAME
    tiers = {"read_notifications": "view", "reply_notification": "important", "dismiss_notification": "normal",
             "clipboard_get": "view", "clipboard_set": "normal", "list_media": "view", "get_media": "view",
             "share_media": "important", "macro_list": "view", "macro_run": "normal", "macro_save": "normal",
             "macro_delete": "important", "schedule_list": "view", "schedule_create": "important", "schedule_delete": "normal"}
    for name, tier in tiers.items():
        assert TOOL_BY_NAME[name]["tier"] == tier, name


def test_macro_save_checks_steps_and_limits():
    from mcp_server import TOOL_BY_NAME, _check_args
    schema = TOOL_BY_NAME["macro_save"]["inputSchema"]
    step = {"tool": "tap_text", "args": {"text": "Chats"}}
    assert _check_args(schema, {"name": "morning", "steps": [step] * 50}) is None
    assert _check_args(schema, {"name": "morning", "steps": [step] * 51}) is not None
    assert _check_args(schema, {"name": "morning", "steps": [{"tool": "share_media", "args": {}}]}) is not None
    assert _check_args(schema, {"name": "m", "steps": [{"tool": "press_key", "args": {"key": "power"}}]}) is not None
    sc = TOOL_BY_NAME["schedule_create"]["inputSchema"]
    assert _check_args(sc, {"macro": "morning", "time": "07:30", "days": ["mon", "fri"]}) is None
    share = TOOL_BY_NAME["share_media"]["inputSchema"]
    assert _check_args(share, {"ids": ["i1"] * 11}) is not None


def test_macro_run_gets_long_ttl_and_image_passes(srv):
    phone = FakePhone(srv, pair(srv), handler=lambda m: {"ok": True, "data": {"tool": m["tool"]},
                                                         **({"image_b64": "aGVsbG8=", "mime": "image/jpeg"} if m["tool"] == "get_media" else {})})
    key = key_for(phone)
    res = mcp(srv, key, "tools/call", {"name": "macro_run", "arguments": {"name_or_id": "morning"}}).json()["result"]
    assert res["isError"] is False and phone.seen[-1]["ttl_ms"] > 100_000
    res = mcp(srv, key, "tools/call", {"name": "get_media", "arguments": {"id": "i42"}}).json()["result"]
    assert res["content"][1]["type"] == "image"
    res = mcp(srv, key, "tools/call", {"name": "reply_notification", "arguments": {"key": "k", "text": "ok"}}).json()["result"]
    assert res["isError"] is False and phone.seen[-1]["tool"] == "reply_notification"
    phone.close()
