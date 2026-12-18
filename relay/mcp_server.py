"""MCP (Streamable HTTP, JSON responses, stateless) on top of the phone hub."""
import json
import logging
import time

import timings

from config import SUPPORTED_PROTOCOLS, VERSION
from phone_hub import PhoneError

log = logging.getLogger("tappilot.mcp")

_INTENT = {"type": "string", "description": "Short plain reason for this step, shown to the user in the log and in approval popups."}
_IMPORTANT = {"type": "boolean", "description": "Set true if this step sends, posts, deletes, installs, uninstalls, changes a setting, shares/uploads, or pays/buys. The user must approve it on the phone."}
_NEXT = {"type": "string", "description": "Short plain next step you plan after this one, shown on the phone's status island (for example \"Type the title\")."}
_ELEMENT = {"type": "string", "description": "Element id from the latest get_screen (for example \"e12\")."}


def _action(props, required=()):
    p = dict(props)
    p["intent"] = _INTENT
    p["important"] = _IMPORTANT
    p["next_step"] = _NEXT
    return {"type": "object", "properties": p, "required": list(required), "additionalProperties": False}


def _view(props=None, required=()):
    return {"type": "object", "properties": props or {}, "required": list(required), "additionalProperties": False}


TOOLS = [
    {"name": "device_status", "tier": "view",
     "description": "Phone status: online, mode (off/view/control), locked, screen on, battery, foreground app. Call this first.",
     "inputSchema": _view(), "annotations": {"readOnlyHint": True}},
    {"name": "screenshot", "tier": "view",
     "description": "Picture of the current screen (resized JPEG). Secure screens such as banking apps show black.",
     "inputSchema": _view({"max_size": {"type": "integer", "minimum": 320, "maximum": 1600,
                                        "description": "Longest side in pixels (default 1024)."}}),
     "annotations": {"readOnlyHint": True}},
    {"name": "get_screen", "tier": "view",
     "description": "Text and elements on screen from the accessibility tree, each with an id, text, type, bounds and flags. Use these ids for tap/type. Password fields are hidden.",
     "inputSchema": _view({"include_all": {"type": "boolean", "description": "Include elements without text (default false)."}}),
     "annotations": {"readOnlyHint": True}},
    {"name": "list_apps", "tier": "view",
     "description": "Installed apps that can be opened (name and package).",
     "inputSchema": _view(), "annotations": {"readOnlyHint": True}},
    {"name": "tap", "tier": "normal",
     "description": "Tap an element by id from get_screen. Coordinates (x, y in screen pixels) only as a fallback. Check the screen again afterwards.",
     "inputSchema": _action({"element_id": _ELEMENT, "x": {"type": "integer"}, "y": {"type": "integer"}})},
    {"name": "tap_text", "tier": "normal",
     "description": "Find visible text (or content description) and tap it. Prefers exact, clickable matches.",
     "inputSchema": _action({"text": {"type": "string"}, "index": {"type": "integer", "minimum": 0,
                             "description": "Which match to tap if there are several (default 0)."}}, ["text"])},
    {"name": "long_press", "tier": "normal",
     "description": "Long press an element by id, or x/y as a fallback.",
     "inputSchema": _action({"element_id": _ELEMENT, "x": {"type": "integer"}, "y": {"type": "integer"},
                             "duration_ms": {"type": "integer", "minimum": 300, "maximum": 3000}})},
    {"name": "swipe", "tier": "normal",
     "description": "Swipe from (x1,y1) to (x2,y2) in screen pixels.",
     "inputSchema": _action({"x1": {"type": "integer"}, "y1": {"type": "integer"}, "x2": {"type": "integer"},
                             "y2": {"type": "integer"}, "duration_ms": {"type": "integer", "minimum": 50, "maximum": 3000}},
                            ["x1", "y1", "x2", "y2"])},
    {"name": "scroll", "tier": "normal",
     "description": "Scroll the screen or a scrollable element. direction = up, down, left or right (direction of content movement you want to see: down shows more below).",
     "inputSchema": _action({"direction": {"type": "string", "enum": ["up", "down", "left", "right"]},
                             "element_id": _ELEMENT}, ["direction"])},
    {"name": "type_text", "tier": "normal",
     "description": "Type text into an input (element id, or the focused input). clear=true replaces existing text. Never use for passwords, PINs or OTPs (blocked).",
     "inputSchema": _action({"text": {"type": "string", "maxLength": 4000}, "element_id": _ELEMENT,
                             "clear": {"type": "boolean"}}, ["text"])},
    {"name": "press_key", "tier": "normal",
     "description": "Press a system key: back, home, recents, notifications, quick_settings, or enter (submit the focused input).",
     "inputSchema": _action({"key": {"type": "string", "enum": ["back", "home", "recents", "notifications",
                                                                "quick_settings", "enter"]}}, ["key"])},
    {"name": "open_app", "tier": "normal",
     "description": "Open an app by its name (as shown on the phone) or package name.",
     "inputSchema": _action({"name": {"type": "string"}}, ["name"])},
    {"name": "open_url", "tier": "normal",
     "description": "Open an http(s) link in the phone's browser.",
     "inputSchema": _action({"url": {"type": "string"}}, ["url"])},
    {"name": "wait_for_text", "tier": "view",
     "description": "Wait until some text appears on screen (or gone=true: disappears). Returns found true/false.",
     "inputSchema": _view({"text": {"type": "string"}, "timeout_s": {"type": "integer", "minimum": 1, "maximum": 30},
                           "gone": {"type": "boolean"}}, ["text"]),
     "annotations": {"readOnlyHint": True}},
    {"name": "finish_task", "tier": "view",
     "description": "Call this once, when the user's whole task is done. The phone goes back to the AI app the user "
                    "started from, hides the AI button and gives the screen back to the user. A new command later starts a new task.",
     "inputSchema": _view({"summary": {"type": "string", "maxLength": 200,
                                       "description": "One short plain line of what was done, shown on the phone."},
                           "intent": _INTENT})},
]
TOOL_BY_NAME = {t["name"]: t for t in TOOLS}

INSTRUCTIONS = (
    "You control the user's Android phone through {app}. Start with device_status. "
    "Before tapping, call get_screen and act on element ids; use coordinates only as a fallback. "
    "After each action check the screen again to confirm it worked. "
    "Set important=true for anything that sends, posts, deletes, installs, changes settings, shares or pays; "
    "the user approves those on the phone and may deny. Fill intent and next_step in plain words; the phone shows them. "
    "Never try to read or enter passwords, PINs, OTPs or "
    "banking details; those are blocked. If the phone is offline, locked or in Off/View mode, tell the user. "
    "The user can pause you or take control from a round button on the phone. If a step returns paused_by_user or "
    "user_has_control, wait a little and check device_status; go on when control_state is \"ai\". "
    "screen_changed_by_user means the user handed the phone back: read the screen again and go on from what you see. "
    "When the whole task is done, call finish_task."
)


def _rpc_error(mid, code, message):
    return {"jsonrpc": "2.0", "id": mid, "error": {"code": code, "message": message}}


def _ok(mid, result):
    return {"jsonrpc": "2.0", "id": mid, "result": result}


def _public_tool(t):
    out = {"name": t["name"], "description": t["description"], "inputSchema": t["inputSchema"]}
    if "annotations" in t:
        out["annotations"] = t["annotations"]
    return out


class McpHandler:
    def __init__(self, settings, hub, store, limiter):
        self.settings = settings
        self.hub = hub
        self.store = store
        self.limiter = limiter

    async def handle(self, msg, ai):
        """One JSON-RPC message -> response dict, or None for notifications/responses."""
        if not isinstance(msg, dict) or msg.get("jsonrpc") != "2.0":
            return _rpc_error(None, -32600, "Invalid request")
        if "method" not in msg:
            return None  # a response from the client; nothing to do
        mid = msg.get("id")
        method = msg.get("method")
        params = msg.get("params") or {}
        if mid is None:
            return None  # notification
        if method == "initialize":
            asked = params.get("protocolVersion")
            version = asked if asked in SUPPORTED_PROTOCOLS else SUPPORTED_PROTOCOLS[0]
            return _ok(mid, {
                "protocolVersion": version,
                "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": self.settings.app_name, "version": VERSION},
                "instructions": INSTRUCTIONS.format(app=self.settings.app_name),
            })
        if method == "ping":
            return _ok(mid, {})
        if method == "tools/list":
            return _ok(mid, {"tools": [_public_tool(t) for t in TOOLS]})
        if method == "tools/call":
            return _ok(mid, await self.call_tool(params.get("name"), params.get("arguments") or {}, ai))
        return _rpc_error(mid, -32601, "Method not found")

    async def call_tool(self, name, args, ai):
        tool = TOOL_BY_NAME.get(name)
        if tool is None:
            return _err("unknown_tool", f"No tool named {name!r}.")
        if not isinstance(args, dict):
            return _err("bad_arguments", "arguments must be an object")
        bad = _check_args(tool["inputSchema"], args)
        if bad:
            return _err("bad_arguments", bad)
        if not self.limiter.allow(ai["id"]):
            return _err("rate_limited", "Too many commands. Wait a few seconds and try again.")
        self.store.touch_ai(ai["id"])
        timeout = self.settings.cmd_timeout
        if name == "wait_for_text":
            timeout = min(int(args.get("timeout_s") or 10), 30) + 5
        if name == "device_status" and not self.hub.online:
            return _text_result({"online": False, "message": "The phone is offline."})
        started = time.monotonic()
        try:
            res = await self.hub.command(name, args, {"id": ai["id"], "name": ai["name"]}, timeout)
        except PhoneError as exc:
            ms = (time.monotonic() - started) * 1000
            log.info("tool %s by %s: %s %dms", name, ai["id"], exc.code, ms)
            timings.record(self.settings.data_dir, name, exc.code, ms)
            return _err(exc.code, exc.message)
        ms = (time.monotonic() - started) * 1000
        phone_ms = res.get("took_ms") if isinstance(res.get("took_ms"), (int, float)) else None
        result = "ok" if res.get("ok") else str((res.get("error") or {}).get("code") or "error")
        log.info("tool %s by %s: %s %dms", name, ai["id"], result, ms)
        timings.record(self.settings.data_dir, name, result, ms, phone_ms)
        if not res.get("ok"):
            e = res.get("error") or {}
            return _err(str(e.get("code") or "failed"), str(e.get("message") or "The phone could not do it."))
        data = res.get("data") or {}
        if name == "device_status":
            data = dict(data, online=True)
        content = [{"type": "text", "text": json.dumps(data, ensure_ascii=False, separators=(",", ":"))}]
        if res.get("image_b64"):
            content.append({"type": "image", "data": res["image_b64"], "mimeType": res.get("mime") or "image/jpeg"})
        return {"content": content, "isError": False}


def _text_result(data):
    return {"content": [{"type": "text", "text": json.dumps(data, ensure_ascii=False)}], "isError": False}


def _err(code, message):
    return {"content": [{"type": "text", "text": f"{code}: {message}"}], "isError": True}


_TYPES = {"string": str, "integer": int, "boolean": bool, "object": dict}


def _check_args(schema, args):
    props = schema.get("properties", {})
    for key in schema.get("required", []):
        if key not in args:
            return f"missing {key}"
    for key, value in args.items():
        spec = props.get(key)
        if spec is None:
            return f"unknown argument {key}"
        want = _TYPES.get(spec.get("type"))
        if want is int and isinstance(value, bool):
            return f"{key} must be an integer"
        if want and not isinstance(value, want):
            return f"{key} must be {spec.get('type')}"
        if "enum" in spec and value not in spec["enum"]:
            return f"{key} must be one of {spec['enum']}"
        if want is int and ("minimum" in spec and value < spec["minimum"] or "maximum" in spec and value > spec["maximum"]):
            return f"{key} out of range"
        if want is str and "maxLength" in spec and len(value) > spec["maxLength"]:
            return f"{key} too long"
    return None
