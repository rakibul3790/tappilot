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
                                        "description": "Longest side in pixels (default 1080)."}}),
     "annotations": {"readOnlyHint": True}},
    {"name": "get_screen", "tier": "view",
     "description": "Elements on screen from the accessibility tree. Use their ids for tap/type. Password fields are hidden. "
                    "mode=\"compact\" (default, small and fast): each element has id, t (text), b (bounds [l,t,r,b]) and "
                    "flags c (clickable), e (editable), s (scrollable), k (checked). mode=\"full\": every field.",
     "inputSchema": _view({"mode": {"type": "string", "enum": ["compact", "full"],
                                    "description": "compact (default) or full."},
                           "include_all": {"type": "boolean", "description": "Include elements without text (default false)."}}),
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
     "description": "Call this once, when the user's whole command is fully done (not between steps). The phone hides the "
                    "AI cursor and button and gives the screen back to the user. A new command later starts a new task.",
     "inputSchema": _view({"summary": {"type": "string", "maxLength": 200,
                                       "description": "One short plain line of what was done, shown on the phone."},
                           "intent": _INTENT})},
]

# Tools that may run inside run_steps (each step keeps its own checks and Important popup on the phone).
STEP_TOOLS = ("tap", "tap_text", "long_press", "swipe", "scroll", "type_text", "press_key", "open_app", "wait_for_text")
MAX_STEPS = 10

TOOLS += [
    {"name": "run_steps", "tier": "normal",
     "description": "Run up to 10 actions in one call, in order, to save time (for example tap a box, type, press enter). "
                    "Allowed tools: " + ", ".join(STEP_TOOLS) + ". Each step is {tool, args} with the same args as that tool. "
                    "Every step still gets the phone's normal checks; a step with important=true waits for the user's approval. "
                    "Stops at the first failed step (stop_on_error, default true). Max 30 seconds in total. "
                    "Returns done, results per step, and stopped_at/reason if it stopped early. Read the screen again afterwards.",
     "inputSchema": _view({"steps": {"type": "array", "minItems": 1, "maxItems": MAX_STEPS,
                                     "items": {"type": "object", "properties": {"tool": {"type": "string", "enum": list(STEP_TOOLS)},
                                                                                "args": {"type": "object"}},
                                               "required": ["tool"], "additionalProperties": False}},
                           "stop_on_error": {"type": "boolean"},
                           "intent": _INTENT}, ["steps"])},
    {"name": "wake_phone", "tier": "normal",
     "description": "Turn the screen on when it is off or locked. A swipe-only lock may be dismissed. With a PIN, pattern, "
                    "password or fingerprint lock, the phone asks the user to unlock and you wait up to wait_unlock_s seconds; "
                    "you never unlock it yourself. Returns screen_on, locked, secure_lock, unlocked_by_user. "
                    "Fails with not_allowed if the user has not turned this on in the app.",
     "inputSchema": _view({"wait_unlock_s": {"type": "integer", "minimum": 0, "maximum": 60,
                                             "description": "How long to wait for the user to unlock (default 30)."},
                           "intent": _INTENT})},
    {"name": "lock_phone", "tier": "normal",
     "description": "Lock the phone (screen off). Use only when the user asks.",
     "inputSchema": _action({})},
    {"name": "keep_screen_on", "tier": "normal",
     "description": "Keep the screen from turning off during a long task (on=true), or let it sleep again (on=false). "
                    "It also stops when the task finishes, is paused or the user takes control.",
     "inputSchema": _action({"on": {"type": "boolean"}}, ["on"])},
]
MAX_MACRO_STEPS = 50
_DAY = {"type": "string", "enum": ["mon", "tue", "wed", "thu", "fri", "sat", "sun"]}

TOOLS += [
    # Point 11: notifications (the user turns this on per app in the phone app; OTP and banking text is hidden).
    {"name": "read_notifications", "tier": "view",
     "description": "Recent notifications from apps the user allowed in the phone app (kept in phone memory only, last 50). "
                    "OTP, banking and private texts show as [hidden]. Returns key, app, title, text, time, can_reply. "
                    "Fails with not_enabled if the user has not turned on Notifications for AI.",
     "inputSchema": _view({"since_min": {"type": "integer", "minimum": 1, "maximum": 1440, "description": "Default 60."},
                           "app": {"type": "string", "description": "Package name to filter, optional."},
                           "limit": {"type": "integer", "minimum": 1, "maximum": 50, "description": "Default 20."}}),
     "annotations": {"readOnlyHint": True}},
    {"name": "reply_notification", "tier": "important",
     "description": "Reply to a notification that has can_reply=true (for example a chat message), using its key. "
                    "The user always approves the reply on the phone.",
     "inputSchema": _view({"key": {"type": "string"}, "text": {"type": "string", "maxLength": 2000},
                           "intent": _INTENT}, ["key", "text"])},
    {"name": "dismiss_notification", "tier": "normal",
     "description": "Clear one notification by its key.",
     "inputSchema": _view({"key": {"type": "string"}, "intent": _INTENT}, ["key"])},
    # Point 12: clipboard.
    {"name": "clipboard_get", "tier": "view",
     "description": "Read the text the user copied. The phone shows a small notice. Password-manager, OTP and card-number "
                    "clips return sensitive=true and no text. Fails with not_enabled if the user has not allowed it.",
     "inputSchema": _view({"intent": _INTENT}), "annotations": {"readOnlyHint": True}},
    {"name": "clipboard_set", "tier": "normal",
     "description": "Copy text to the phone's clipboard (max 10,000 characters), for example to paste it into an app.",
     "inputSchema": _view({"text": {"type": "string", "maxLength": 10000}, "intent": _INTENT}, ["text"])},
    # Point 13: photos and files.
    {"name": "list_media", "tier": "view",
     "description": "List photos, videos or media files in Downloads (newest first): id, name, date, size, album. "
                    "Albums the user hid are never listed. Fails with not_enabled if the user has not allowed photos and files.",
     "inputSchema": _view({"type": {"type": "string", "enum": ["image", "video", "download"], "description": "Default image."},
                           "since_days": {"type": "integer", "minimum": 1, "maximum": 3650},
                           "album": {"type": "string"},
                           "limit": {"type": "integer", "minimum": 1, "maximum": 50, "description": "Default 20."}}),
     "annotations": {"readOnlyHint": True}},
    {"name": "get_media", "tier": "view",
     "description": "Small preview picture (JPEG) of one item from list_media, so you can see it. The original file never leaves the phone.",
     "inputSchema": _view({"id": {"type": "string"},
                           "max_size": {"type": "integer", "minimum": 128, "maximum": 1024, "description": "Default 512."}}, ["id"]),
     "annotations": {"readOnlyHint": True}},
    {"name": "share_media", "tier": "important",
     "description": "Share up to 10 items from list_media, optionally straight to one app (to_package, for example com.whatsapp), "
                    "with optional text. The user always approves on the phone and sees the pictures first.",
     "inputSchema": _view({"ids": {"type": "array", "minItems": 1, "maxItems": 10, "items": {"type": "string"}},
                           "to_package": {"type": "string"}, "text": {"type": "string", "maxLength": 2000},
                           "intent": _INTENT}, ["ids"])},
    # Point 14: macros (saved on the phone).
    {"name": "macro_list", "tier": "view",
     "description": "Saved macros on the phone: id, name, phrases, steps_count, ask_before_run, last_run.",
     "inputSchema": _view(), "annotations": {"readOnlyHint": True}},
    {"name": "macro_run", "tier": "normal",
     "description": "Run a saved macro by name, phrase or id. Each step keeps the phone's normal checks and Important popup. "
                    "Stops at the first failed step and returns done, failed_step and the reason; you can take over from there.",
     "inputSchema": _view({"name_or_id": {"type": "string"}, "intent": _INTENT}, ["name_or_id"])},
    {"name": "macro_save", "tier": "normal",
     "description": "Save steps as a macro to run later with one phrase (max 50 steps, 50 macros). Steps use the run_steps "
                    "format: {tool, args}. Prefer tap_text over coordinates so the macro still works when the layout moves. "
                    "Saving with an existing name replaces that macro.",
     "inputSchema": _view({"name": {"type": "string", "maxLength": 60},
                           "phrases": {"type": "array", "maxItems": 10, "items": {"type": "string"}},
                           "steps": {"type": "array", "minItems": 1, "maxItems": MAX_MACRO_STEPS,
                                     "items": {"type": "object", "properties": {"tool": {"type": "string", "enum": list(STEP_TOOLS)},
                                                                                "args": {"type": "object"}},
                                               "required": ["tool"], "additionalProperties": False}},
                           "ask_before_run": {"type": "boolean"}, "intent": _INTENT}, ["name", "steps"])},
    {"name": "macro_delete", "tier": "important",
     "description": "Delete a saved macro (the user approves on the phone). Its schedules are deleted too.",
     "inputSchema": _view({"name_or_id": {"type": "string"}, "intent": _INTENT}, ["name_or_id"])},
    # Point 15: schedules (run a saved macro at a time; kept and fired by the phone itself).
    {"name": "schedule_list", "tier": "view",
     "description": "Schedules on the phone: id, macro, time, days, enabled, next_run, last_result.",
     "inputSchema": _view(), "annotations": {"readOnlyHint": True}},
    {"name": "schedule_create", "tier": "important",
     "description": "Run a saved macro at a set time in the phone's time zone (max 20 schedules). A schedule can only run a "
                    "saved macro, not a free AI task. Give days (list), daily=true, or a date (YYYY-MM-DD) for one time. "
                    "The user confirms on the phone.",
     "inputSchema": _view({"macro": {"type": "string", "description": "Macro name or id."},
                           "time": {"type": "string", "description": "24-hour HH:MM, for example 07:30."},
                           "days": {"type": "array", "minItems": 1, "maxItems": 7, "items": _DAY},
                           "daily": {"type": "boolean"},
                           "date": {"type": "string", "description": "YYYY-MM-DD for a one-time run."},
                           "intent": _INTENT}, ["macro", "time"])},
    {"name": "schedule_delete", "tier": "normal",
     "description": "Delete a schedule by id.",
     "inputSchema": _view({"id": {"type": "string"}, "intent": _INTENT}, ["id"])},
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
    "When the whole task is done, call finish_task. "
    "To go faster: use get_screen (compact by default) and group simple actions with run_steps. "
    "Action results include changed (did the screen react) and sometimes recovered (the phone retried a tap or closed a "
    "harmless popup itself). blocked_by_dialog means a permission or install dialog is on top: only the user answers it. "
    "If the phone is locked and device_status shows can_wake=true, call wake_phone and wait for the user to unlock. "
    "Notifications, clipboard and photos work only after the user turns them on in the phone app (else not_enabled). "
    "For a task the user repeats, offer to save it with macro_save; macro_run runs it, schedule_create runs it at a time."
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
        self._touched = {}  # ai id -> monotonic time of the last last_used write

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
        now = time.monotonic()
        if now - self._touched.get(ai["id"], -1e9) >= 60:  # write last_used at most once a minute per AI
            self._touched[ai["id"]] = now
            self.store.touch_ai(ai["id"])
        timeout = self.settings.cmd_timeout
        if name == "wait_for_text":
            timeout = min(int(args.get("timeout_s") or 10), 30) + 5
        elif name == "run_steps":
            timeout = 45
        elif name == "wake_phone":
            timeout = int(args.get("wait_unlock_s", 30)) + 10
        elif name == "macro_run":
            timeout = 300
        elif name in ("reply_notification", "share_media", "macro_delete", "schedule_create", "clipboard_get"):
            timeout = max(timeout, self.settings.approval_timeout + 15)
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


_TYPES = {"string": str, "integer": int, "boolean": bool, "object": dict, "array": list}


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
        if want is list:
            if "minItems" in spec and len(value) < spec["minItems"]:
                return f"{key} needs at least {spec['minItems']} item(s)"
            if "maxItems" in spec and len(value) > spec["maxItems"]:
                return f"{key} has more than {spec['maxItems']} items"
    if "steps" in args and isinstance(args["steps"], list) and "steps" in props:
        return _check_steps(args["steps"])
    return None


def _check_steps(steps):
    """Each run_steps step must be an allowed tool with valid args for that tool."""
    for i, st in enumerate(steps):
        if not isinstance(st, dict):
            return f"step {i} must be an object"
        extra = set(st) - {"tool", "args"}
        if extra:
            return f"step {i}: unknown key {sorted(extra)[0]}"
        name = st.get("tool")
        if name not in STEP_TOOLS:
            return f"step {i}: {name!r} can't be used in run_steps"
        sargs = st.get("args", {})
        if not isinstance(sargs, dict):
            return f"step {i}: args must be an object"
        bad = _check_args(TOOL_BY_NAME[name]["inputSchema"], sargs)
        if bad:
            return f"step {i} ({name}): {bad}"
    return None
