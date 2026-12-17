#!/usr/bin/env python3
"""TapPilot Phase 0 mockups. Builds one SVG per screen, then PNG (3x) with rsvg-convert.
App name comes from one config value (APP_NAME) so it can change later."""
import os, subprocess, random
from xml.sax.saxutils import escape
from PIL import ImageFont

APP_NAME = "TapPilot"          # working name, single place
RELAY = "relay.example.com"    # placeholder domain
VERSION = "0.1.0"

OUT = os.path.dirname(os.path.abspath(__file__))
W, H = 360, 780

BG, SURF, LINE, LINE2 = "#FAFAF8", "#FFFFFF", "#ECEBE7", "#F2F1EE"
T1, T2, T3 = "#1F2226", "#6B7076", "#A2A6AB"
ACC, ACC_BG, ACC_LINE = "#2F6B5F", "#EEF4F1", "#CFE0DA"
RED, RED_BG, RED_LINE = "#A8463B", "#FBF2F0", "#EBCFC9"
AMB, AMB_BG = "#94661D", "#FAF3E6"
OK = "#3C8C6E"

FONTS = {400: "/usr/share/fonts/opentype/inter/Inter-Regular.otf",
         500: "/usr/share/fonts/opentype/inter/Inter-Medium.otf"}
_fc = {}
def tw(s, size, weight=400):
    k = (size, weight)
    if k not in _fc:
        _fc[k] = ImageFont.truetype(FONTS[weight], size * 10)
    return _fc[k].getlength(s) / 10

ICONS = {
 "home": '<path d="M3.5 10.5 12 3.5l8.5 7V19.5a1 1 0 0 1-1 1H15v-6H9v6H4.5a1 1 0 0 1-1-1z"/>',
 "link": '<path d="M10 14a4 4 0 0 0 5.66 0l3-3a4 4 0 0 0-5.66-5.66l-1 1"/><path d="M14 10a4 4 0 0 0-5.66 0l-3 3a4 4 0 0 0 5.66 5.66l1-1"/>',
 "list": '<path d="M9 6h11M9 12h11M9 18h11"/><circle cx="4.5" cy="6" r=".6"/><circle cx="4.5" cy="12" r=".6"/><circle cx="4.5" cy="18" r=".6"/>',
 "sliders": '<path d="M4 7h9M17 7h3M4 17h3M11 17h9"/><circle cx="15" cy="7" r="2"/><circle cx="9" cy="17" r="2"/>',
 "shield": '<path d="M12 3.2 19 6v5.6c0 4.3-2.9 7.4-7 9.2-4.1-1.8-7-4.9-7-9.2V6z"/>',
 "shieldcheck": '<path d="M12 3.2 19 6v5.6c0 4.3-2.9 7.4-7 9.2-4.1-1.8-7-4.9-7-9.2V6z"/><path d="m9 12 2.2 2.2L15.5 10"/>',
 "check": '<path d="m5 12.5 4.5 4.5L19 7.5"/>',
 "x": '<path d="M6.5 6.5l11 11M17.5 6.5l-11 11"/>',
 "chev": '<path d="m9.5 6 6 6-6 6"/>',
 "chevdown": '<path d="m6 9.5 6 6 6-6"/>',
 "stop": '<rect x="6" y="6" width="12" height="12" rx="2"/>',
 "eye": '<path d="M2.5 12S6 5.5 12 5.5 21.5 12 21.5 12 18 18.5 12 18.5 2.5 12 2.5 12z"/><circle cx="12" cy="12" r="2.8"/>',
 "pointer": '<path d="M6 3.5 18.5 11l-5.6 1.4L10 18z"/><path d="m13 12.5 4.5 5"/>',
 "battery": '<rect x="2.5" y="7.5" width="16" height="9" rx="2"/><path d="M21.5 10.5v3"/>',
 "clock": '<circle cx="12" cy="12" r="8.5"/><path d="M12 7.5V12l3 2"/>',
 "copy": '<rect x="9" y="9" width="11" height="11" rx="2"/><path d="M5.5 15H5a1.5 1.5 0 0 1-1.5-1.5V5A1.5 1.5 0 0 1 5 3.5h8.5A1.5 1.5 0 0 1 15 5v.5"/>',
 "bell": '<path d="M6.5 9a5.5 5.5 0 0 1 11 0c0 6 2.5 7.5 2.5 7.5H4S6.5 15 6.5 9z"/><path d="M10 19.5a2 2 0 0 0 4 0"/>',
 "access": '<circle cx="12" cy="4.8" r="1.5"/><path d="M5 8.5 12 10l7-1.5M12 10v4.5m0 0-3 6m3-6 3 6"/>',
 "layers": '<path d="m12 3.5 8.5 4.5-8.5 4.5L3.5 8z"/><path d="m3.5 12.5 8.5 4.5 8.5-4.5"/>',
 "lock": '<rect x="5" y="10.5" width="14" height="10" rx="2"/><path d="M8 10.5V7.5a4 4 0 0 1 8 0v3"/>',
 "leaf": '<path d="M5 19c0-8 5-13.5 14-14 0 9-5.5 14-14 14z"/><path d="M5 19c3-4 6-6.5 9-8"/>',
 "power": '<path d="M12 3.5v8"/><path d="M7 6.5a7 7 0 1 0 10 0"/>',
 "key": '<circle cx="8" cy="15" r="4"/><path d="m11 12 8.5-8.5M16 7l2.5 2.5"/>',
 "info": '<circle cx="12" cy="12" r="8.5"/><path d="M12 11v5M12 8h.01"/>',
 "send": '<path d="M4 11.5 20 4l-6.5 16-2.6-6.9z"/><path d="m10.9 13.1 4-4"/>',
 "trash": '<path d="M4.5 7h15M9.5 7V4.5h5V7M6.5 7l1 12.5h9l1-12.5"/>',
 "qr": '<rect x="4" y="4" width="6" height="6" rx="1"/><rect x="14" y="4" width="6" height="6" rx="1"/><rect x="4" y="14" width="6" height="6" rx="1"/><path d="M14 14h2v2M20 14v6h-6M17 17v3"/>',
 "server": '<rect x="4" y="4" width="16" height="7" rx="1.5"/><rect x="4" y="13" width="16" height="7" rx="1.5"/><path d="M8 7.5h.01M8 16.5h.01"/>',
 "phone": '<rect x="7" y="2.5" width="10" height="19" rx="2.2"/><path d="M11 18.5h2"/>',
 "spark": '<path d="M12 4v4M12 16v4M4 12h4M16 12h4M6.5 6.5l2.5 2.5M15 15l2.5 2.5M17.5 6.5 15 9M9 15l-2.5 2.5"/>',
 "alert": '<path d="M12 4 21 19.5H3z"/><path d="M12 10v4.5M12 17h.01"/>',
 "back": '<path d="m14.5 6-6 6 6 6"/>',
 "dot3": '<circle cx="5" cy="12" r=".8"/><circle cx="12" cy="12" r=".8"/><circle cx="19" cy="12" r=".8"/>',
 "wifi": '<path d="M3 9a13 13 0 0 1 18 0M6 12.5a8.5 8.5 0 0 1 12 0M9 16a4 4 0 0 1 6 0"/><circle cx="12" cy="19" r=".6"/>',
 "refresh": '<path d="M19.5 12a7.5 7.5 0 1 1-2.2-5.3M19.5 4.5v4h-4"/>',
 "search": '<circle cx="11" cy="11" r="6.5"/><path d="m16 16 4 4"/>',
}

def ic(name, x, y, size=18, color=T2, sw=1.3):
    s = size / 24
    return (f'<g transform="translate({x},{y}) scale({s})" fill="none" stroke="{color}" '
            f'stroke-width="{sw/s:.2f}" stroke-linecap="round" stroke-linejoin="round">{ICONS[name]}</g>')

def t(x, y, s, size=13, color=T1, weight=400, anchor="start", mono=False, ls=0):
    fam = "DejaVu Sans Mono" if mono else "Inter"
    l = f' letter-spacing="{ls}"' if ls else ""
    return (f'<text x="{x}" y="{y}" font-family="{fam}" font-size="{size}" font-weight="{weight}" '
            f'fill="{color}" text-anchor="{anchor}"{l}>{escape(s)}</text>')

def r(x, y, w, h, rx=12, fill=SURF, stroke=LINE, sw=1):
    st = f' stroke="{stroke}" stroke-width="{sw}"' if stroke else ""
    return f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="{rx}" fill="{fill}"{st}/>'

def ln(x1, y1, x2, y2, c=LINE, sw=1):
    return f'<line x1="{x1}" y1="{y1}" x2="{x2}" y2="{y2}" stroke="{c}" stroke-width="{sw}"/>'

def dot(x, y, rr=3.5, c=OK):
    return f'<circle cx="{x}" cy="{y}" r="{rr}" fill="{c}"/>'

def chip(x, y, label, fg=T2, bg=LINE2, size=10.5, anchor="start", h=20):
    w = tw(label, size, 500) + 16
    if anchor == "end":
        x = x - w
    return r(x, y, w, h, h / 2, bg, None) + t(x + w / 2, y + h / 2 + size * 0.36, label, size, fg, 500, "middle")

def btn(x, y, w, h, label, kind="ghost", icon=None, size=12.5):
    if kind == "primary":
        bg, fg, st = ACC, "#FFFFFF", None
    elif kind == "danger":
        bg, fg, st = RED_BG, RED, RED_LINE
    else:
        bg, fg, st = SURF, T1, LINE
    out = r(x, y, w, h, h / 2 if h <= 36 else 14, bg, st)
    lw = tw(label, size, 500)
    if icon:
        gap, isz = 7, size + 4
        total = isz + gap + lw
        sx = x + (w - total) / 2
        out += ic(icon, sx, y + (h - isz) / 2, isz, fg, 1.4)
        out += t(sx + isz + gap, y + h / 2 + size * 0.36, label, size, fg, 500)
    else:
        out += t(x + w / 2, y + h / 2 + size * 0.36, label, size, fg, 500, "middle")
    return out

def statusbar(control=False, dark=False):
    c = T1
    out = t(24, 24, "9:41", 12.5, c, 500)
    out += ic("wifi", 292, 12, 15, c, 1.5) + ic("battery", 312, 11.5, 17, c, 1.4)
    out += t(334, 24, "74", 11, c, 500, "start")
    if control:
        lab = "Control on"
        w = tw(lab, 10.5, 500) + 26
        x = (W - w) / 2
        out += r(x, 10, w, 20, 10, ACC_BG, ACC_LINE) + dot(x + 11, 20, 3, ACC) + t(x + 19, 23.8, lab, 10.5, ACC, 500)
    return out

def header(title, sub=None, back=False):
    out = ""
    x = 24
    if back:
        out += ic("back", 18, 54, 20, T1, 1.4)
        x = 46
    out += t(x, 70, title, 19, T1, 500, ls=-0.2)
    if sub:
        out += t(24, 92, sub, 12, T2)
    return out

def nav(active):
    items = [("home", "Home"), ("link", "Connect"), ("list", "Activity"), ("sliders", "Settings")]
    out = r(0, 722, W, 58, 0, SURF, None) + ln(0, 722, W, 722)
    cw = W / 4
    for i, (icn, lab) in enumerate(items):
        cx = cw * i + cw / 2
        c = ACC if lab == active else T3
        if lab == active:
            out += r(cx - 24, 729, 48, 26, 13, ACC_BG, None)
        out += ic(icn, cx - 9.5, 732.5, 19, c, 1.4)
        out += t(cx, 768, lab, 10, c if lab == active else T2, 500 if lab == active else 400, "middle")
    return out

def svg(body, name):
    s = (f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}">'
         f'<defs><clipPath id="c"><rect width="{W}" height="{H}" rx="30"/></clipPath></defs>'
         f'<g clip-path="url(#c)"><rect width="{W}" height="{H}" fill="{BG}"/>{body}</g>'
         f'<rect x=".5" y=".5" width="{W-1}" height="{H-1}" rx="30" fill="none" stroke="#E2E1DC"/></svg>')
    p = os.path.join(OUT, "svg", name + ".svg")
    os.makedirs(os.path.dirname(p), exist_ok=True)
    open(p, "w").write(s)
    png = os.path.join(OUT, "png", name + ".png")
    os.makedirs(os.path.dirname(png), exist_ok=True)
    subprocess.run(["rsvg-convert", "-z", "3", "-o", png, p], check=True)
    return png

# ---------------- screens ----------------

def home():
    b = statusbar(control=True)
    # brand row
    b += r(24, 50, 30, 30, 9, SURF, LINE) + ic("pointer", 30, 56, 18, ACC, 1.4)
    b += t(62, 70, APP_NAME, 15.5, T1, 500)
    b += r(300, 50, 36, 30, 15, SURF, LINE) + ic("shieldcheck", 308, 55, 20, T2, 1.3)
    # connection card
    y = 98
    b += r(24, y, 312, 92, 16)
    b += dot(44, y + 25, 4, OK) + t(56, y + 29, "Connected", 13.5, T1, 500)
    b += chip(320, y + 15, "42 ms", T2, LINE2, anchor="end")
    b += t(44, y + 52, f"Relay  ·  {RELAY}", 11.5, T2)
    b += t(44, y + 72, "Claude  ·  last command 1 min ago", 11.5, T2)
    # mode
    y = 206
    b += t(24, y + 12, "Mode", 11.5, T2, 500)
    b += t(336, y + 12, "Off after 27:12", 11, T3, anchor="end")
    y += 22
    b += r(24, y, 312, 40, 20, LINE2, None)
    seg = [("Off", None), ("View only", "eye"), ("Control on", "pointer")]
    sw = 312 / 3
    for i, (lab, icn) in enumerate(seg):
        sx = 24 + sw * i
        if i == 2:
            b += r(sx + 3, y + 3, sw - 6, 34, 17, SURF, LINE)
        c = T1 if i == 2 else T2
        b += t(sx + sw / 2, y + 24.5, lab, 12, c, 500 if i == 2 else 400, "middle")
    # timer line
    y += 50
    b += r(24, y, 312, 3, 1.5, LINE, None) + r(24, y, 312 * 0.9, 3, 1.5, ACC, None)
    # tiles 2x2 equal
    y = 308
    tiles = [("Commands today", "38", "list"), ("Approved", "3", "shieldcheck"),
             ("Connected for", "6h 12m", "clock"), ("Phone", "Unlocked", "phone")]
    tw_, th = 152, 74
    for i, (lab, val, icn) in enumerate(tiles):
        tx = 24 + (i % 2) * (tw_ + 8)
        ty = y + (i // 2) * (th + 8)
        b += r(tx, ty, tw_, th, 14)
        b += ic(icn, tx + 14, ty + 14, 16, T3, 1.3)
        b += t(tx + 14, ty + 50, val, 15.5, T1, 500, ls=-0.1)
        b += t(tx + 14, ty + 65, lab, 10.5, T2)
    # recent
    y = 490
    b += t(24, y, "Recent", 11.5, T2, 500) + t(336, y, "See all", 11.5, ACC, 500, "end")
    rows = [("21:42", "tap_text", "“Send” in Messages", "ok"),
            ("21:41", "type_text", "Note: “Buy milk”", "ok"),
            ("21:40", "screenshot", "540 × 1170, 61 KB", "ok")]
    y += 12
    b += r(24, y, 312, 3 * 40, 14)
    for i, (tm, tool, desc, st) in enumerate(rows):
        ry = y + i * 40
        if i:
            b += ln(38, ry, 322, ry, LINE2)
        b += t(38, ry + 25, tm, 11, T3)
        b += t(78, ry + 25, tool, 11, T1, mono=True)
        b += t(158, ry + 25, desc, 11, T2)
        b += ic("check", 304, ry + 13, 14, OK, 1.6)
    # stop button
    b += btn(24, 652, 312, 52, "Stop control", "danger", "stop", 13.5)
    b += nav("Home")
    return svg(b, "01-home")

def qr(x, y, size, n=21, seed=7):
    rnd = random.Random(seed)
    cell = size / n
    out = r(x - 8, y - 8, size + 16, size + 16, 12, SURF, LINE)
    def finder(cx, cy):
        o = f'<rect x="{x+cx*cell}" y="{y+cy*cell}" width="{7*cell}" height="{7*cell}" fill="none" stroke="{T1}" stroke-width="{cell}" rx="{cell}"/>'
        o += f'<rect x="{x+(cx+2)*cell}" y="{y+(cy+2)*cell}" width="{3*cell}" height="{3*cell}" fill="{T1}" rx="{cell*0.4}"/>'
        return o
    for i in range(n):
        for j in range(n):
            if (i < 8 and j < 8) or (i > n - 9 and j < 8) or (i < 8 and j > n - 9):
                continue
            if rnd.random() < 0.46:
                out += f'<rect x="{x+i*cell+0.3:.2f}" y="{y+j*cell+0.3:.2f}" width="{cell-0.6:.2f}" height="{cell-0.6:.2f}" rx="{cell*0.25:.2f}" fill="{T1}"/>'
    out += finder(0.5, 0.5) + finder(n - 7.5, 0.5) + finder(0.5, n - 7.5)
    return out

def connect():
    b = statusbar()
    b += header("Connect an AI", "Works with Claude and other custom MCP apps.")
    # this phone
    y = 110
    b += r(24, y, 312, 52, 14)
    b += ic("phone", 38, y + 16, 18, T2) + t(64, y + 22, "This phone is paired", 12.5, T1, 500)
    b += t(64, y + 38, RELAY, 11, T2) + ic("check", 308, y + 18, 15, OK, 1.6)
    # step 1
    y = 182
    b += t(24, y, "1", 11, ACC, 500) + t(38, y, "Add this server in your AI app", 12.5, T1, 500)
    y += 12
    b += r(24, y, 312, 42, 12, SURF, LINE)
    b += t(38, y + 26, f"https://{RELAY}/mcp", 11.5, T1, mono=True)
    b += r(292, y + 7, 36, 28, 14, LINE2, None) + ic("copy", 302, y + 13, 16, T2, 1.3)
    b += t(24, y + 62, "Claude: Settings → Connectors → Add custom connector", 11, T2)
    # step 2
    y = 290
    b += t(24, y, "2", 11, ACC, 500) + t(38, y, "When it asks to sign in, approve here", 12.5, T1, 500)
    y += 14
    b += r(24, y, 312, 176, 16)
    b += qr(44, y + 26, 112)
    b += t(184, y + 40, "Pairing code", 11, T2)
    b += t(184, y + 72, "482 913", 26, T1, 400, mono=True, ls=1)
    b += t(184, y + 98, "One-time use", 11, T2)
    b += t(184, y + 116, "Expires in 4:52", 11, AMB)
    b += btn(184, y + 132, 132, 30, "New code", "ghost", "refresh", 11.5)
    # step 3
    y = 514
    b += t(24, y, "3", 11, ACC, 500) + t(38, y, "Name it and allow", 12.5, T1, 500)
    b += t(38, y + 20, "You’ll see the AI’s name here. Each AI gets its own", 11, T2)
    b += t(38, y + 36, "access, and you can remove it any time.", 11, T2)
    # waiting state
    y = 574
    b += r(24, y, 312, 48, 14, ACC_BG, ACC_LINE)
    b += f'<circle cx="46" cy="{y+24}" r="7" fill="none" stroke="{ACC_LINE}" stroke-width="1.6"/>'
    b += f'<path d="M46 {y+17} a7 7 0 0 1 7 7" fill="none" stroke="{ACC}" stroke-width="1.6" stroke-linecap="round"/>'
    b += t(64, y + 29, "Waiting for an AI to sign in…", 12, ACC, 500)
    # footer link
    b += ic("key", 24, 644, 15, T2) + t(46, 656, "App can’t sign in? Create an access key instead", 11, T2)
    b += ic("chev", 322, 645, 13, T3)
    b += nav("Connect")
    return svg(b, "02-connect")

def permissions():
    b = statusbar()
    b += header("Permissions", "4 of 6 ready. Tap one to open its Android setting.", back=True)
    b += r(24, 108, 312, 3, 1.5, LINE, None) + r(24, 108, 312 * 4 / 6, 3, 1.5, ACC, None)
    items = [
        ("access", "Accessibility service", "Read the screen, tap, type", True, "Open"),
        ("lock", "Allow restricted settings", "Needed for sideloaded apps", True, "Open"),
        ("layers", "Display over other apps", "Approval popup and indicator", True, "Open"),
        ("bell", "Notifications", "Stop button in the shade", True, "Open"),
        ("leaf", "Unrestricted battery", "Keeps the connection alive", False, "Allow"),
        ("info", "Notification access", "For get_notifications (Phase 2)", False, "Grant"),
    ]
    y = 128
    rh = 70
    for i, (icn, name, desc, ok, act) in enumerate(items):
        ry = y + i * (rh + 8)
        b += r(24, ry, 312, rh, 14)
        b += r(38, ry + 17, 36, 36, 11, ACC_BG if ok else LINE2, None)
        b += ic(icn, 46, ry + 25, 20, ACC if ok else T2, 1.3)
        b += t(86, ry + 30, name, 12.5, T1, 500)
        b += t(86, ry + 48, desc, 11, T2)
        if ok:
            b += ic("check", 262, ry + 26, 15, OK, 1.6) + t(280, ry + 37.5, "On", 11, OK, 500)
            b += ic("chev", 312, ry + 28, 14, T3, 1.4)
        else:
            b += btn(256, ry + 21, 66, 28, act, "primary", None, 11.5)
    b += ic("info", 24, 600, 15, T3) + t(46, 611.5, "Screenshots use the Accessibility service (Android 11+).", 10.5, T2)
    b += t(46, 627, "No root needed.", 10.5, T2)
    b += btn(24, 652, 312, 46, "Continue", "ghost", None, 13)
    return svg(b, "03-permissions")

def activity():
    b = statusbar(control=True)
    b += header("Activity")
    b += r(300, 50, 36, 30, 15, SURF, LINE) + ic("search", 309, 56, 18, T2, 1.4)
    # filter chips same width
    labels = ["All", "Important", "Blocked", "Failed"]
    cw, gap = 72, 8
    for i, lab in enumerate(labels):
        x = 24 + i * (cw + gap)
        if i == 0:
            b += r(x, 92, cw, 28, 14, T1, None) + t(x + cw / 2, 110, lab, 11.5, "#FFFFFF", 500, "middle")
        else:
            b += r(x, 92, cw, 28, 14, SURF, LINE) + t(x + cw / 2, 110, lab, 11.5, T2, 400, "middle")
    rows = [
        ("21:42", "tap_text", "“Send” in Messages", "Approved by you", "imp"),
        ("21:42", "type_text", "“Running 10 min late”", "Claude", "ok"),
        ("21:41", "open_app", "Messages", "Claude", "ok"),
        ("21:41", "get_screen", "42 elements", "Claude", "ok"),
        ("21:38", "tap", "Buy now · Shop app", "Denied by you", "deny"),
        ("21:37", "type_text", "Password field", "Blocked · never allowed", "never"),
        ("21:30", "device_status", "Phone locked", "Muse", "warn"),
    ]
    y = 146
    b += t(24, y, "Today", 11.5, T2, 500)
    y += 12
    rh = 56
    b += r(24, y, 312, rh * len(rows), 14)
    for i, (tm, tool, desc, who, st) in enumerate(rows):
        ry = y + i * rh
        if i:
            b += ln(38, ry, 322, ry, LINE2)
        b += t(38, ry + 24, tm, 11, T3)
        b += t(80, ry + 24, tool, 11, T1, mono=True)
        b += t(80, ry + 42, desc, 11, T2)
        if st == "ok":
            b += ic("check", 306, ry + 15, 14, OK, 1.6)
            b += t(322, ry + 42, who, 10.5, T3, anchor="end")
        elif st == "imp":
            b += chip(322, ry + 11, "Important", AMB, AMB_BG, 10, "end", 18)
            b += t(322, ry + 42, who, 10.5, OK, anchor="end")
        elif st == "deny":
            b += chip(322, ry + 11, "Important", AMB, AMB_BG, 10, "end", 18)
            b += t(322, ry + 42, who, 10.5, RED, anchor="end")
        elif st == "never":
            b += chip(322, ry + 11, "Never", RED, RED_BG, 10, "end", 18)
            b += t(322, ry + 42, who, 10.5, RED, anchor="end")
        else:
            b += ic("lock", 306, ry + 14, 15, AMB, 1.4)
            b += t(322, ry + 42, who, 10.5, T3, anchor="end")
    y += rh * len(rows) + 22
    b += t(24, y + 8, "Yesterday", 11.5, T2, 500)
    b += r(24, y + 20, 312, 44, 14)
    b += t(38, y + 46, "18:05", 11, T3) + t(80, y + 46, "112 commands", 11, T1) + ic("chev", 308, y + 35, 14, T3)
    b += nav("Activity")
    return svg(b, "04-activity")

def toggle(x, y, on=True, locked=False):
    bg = ACC if on else LINE
    out = r(x, y, 38, 22, 11, bg if not locked else ACC_LINE, None)
    cx = x + 27 if on else x + 11
    out += f'<circle cx="{cx}" cy="{y+11}" r="8" fill="#FFFFFF"/>'
    return out

def settings():
    b = statusbar()
    b += header("Settings")
    # control section
    y = 92
    b += t(24, y + 10, "Control", 11.5, T2, 500)
    y += 20
    rows = [("clock", "Auto-off timer", "Control turns off after", "30 min", "select"),
            ("shield", "Ask before important actions", "Always on", None, "lock"),
            ("eye", "Mask password fields", "Always on", None, "lock"),
            ("layers", "On-screen indicator", "Shows while Control is on", None, "on")]
    rh = 54
    b += r(24, y, 312, rh * len(rows), 14)
    for i, (icn, name, desc, val, kind) in enumerate(rows):
        ry = y + i * rh
        if i:
            b += ln(38, ry, 322, ry, LINE2)
        b += ic(icn, 38, ry + 18, 18, T2)
        b += t(66, ry + 24, name, 12.5, T1, 500)
        b += t(66, ry + 41, desc, 11, T2)
        if kind == "select":
            b += r(240, ry + 13, 82, 28, 14, LINE2, None) + t(254, ry + 31.5, val, 11.5, T1, 500)
            b += ic("chevdown", 302, ry + 21, 12, T2, 1.5)
        elif kind == "lock":
            b += toggle(284, ry + 16, True, True) + ic("lock", 266, ry + 19, 13, T3, 1.4)
        else:
            b += toggle(284, ry + 16, True)
    # AI access, equal cards
    y = 352
    b += t(24, y, "AI access", 11.5, T2, 500) + t(336, y, "2 active", 11, T3, anchor="end")
    y += 12
    ais = [("Claude", "Sign-in  ·  used 1 min ago", "", "C"),
           ("Muse", "Access key  ·  used yesterday", "", "M")]
    ch = 74
    for i, (name, how, last, ini) in enumerate(ais):
        cy = y + i * (ch + 8)
        b += r(24, cy, 312, ch, 14)
        b += f'<circle cx="54" cy="{cy+37}" r="16" fill="{LINE2}"/>' + t(54, cy + 41.5, ini, 12.5, T1, 500, "middle")
        b += t(82, cy + 31, name, 12.5, T1, 500)
        b += t(82, cy + 48, how, 11, T2)
        b += btn(250, cy + 23, 72, 28, "Remove", "danger", None, 11.5)
    # relay
    y = 548
    b += t(24, y, "Connection", 11.5, T2, 500)
    y += 12
    b += r(24, y, 312, 108, 14)
    b += ic("server", 38, y + 17, 18, T2) + t(66, y + 30, "Relay server", 12.5, T1, 500)
    b += t(322, y + 30, RELAY, 11, T2, anchor="end")
    b += ln(38, y + 54, 322, y + 54, LINE2)
    b += ic("phone", 38, y + 71, 18, RED) + t(66, y + 84, "Unpair this phone", 12.5, RED, 500)
    b += ic("chev", 308, y + 73, 14, T3)
    b += t(24, y + 128, f"{APP_NAME} {VERSION}  ·  logs stay on this phone", 10.5, T3)
    b += nav("Settings")
    return svg(b, "05-settings")

def popup():
    # background: a generic messages app, dimmed
    b = statusbar(control=True)
    b += ic("back", 18, 52, 20, T1, 1.4)
    b += f'<circle cx="62" cy="62" r="14" fill="{LINE2}"/>' + t(62, 66.5, "A", 12, T1, 500, "middle")
    b += t(84, 60, "Arif", 13.5, T1, 500) + t(84, 76, "Messages", 11, T2)
    b += r(24, 120, 210, 40, 16, SURF, LINE) + t(38, 145, "Are you coming tonight?", 12, T1)
    b += r(24, 670, 312, 42, 21, SURF, LINE) + t(42, 696, "Running 10 min late, see you at 8.", 12, T1)
    b += f'<rect width="{W}" height="{H}" fill="#1F2226" fill-opacity=".32"/>'
    # sheet
    sy = 300
    b += r(0, sy, W, H - sy + 30, 26, SURF, None)
    b += r(W / 2 - 18, sy + 10, 36, 4, 2, LINE, None)
    b += r(24, sy + 30, 36, 36, 11, AMB_BG, None) + ic("shield", 32, sy + 38, 20, AMB, 1.4)
    b += t(72, sy + 44, "Important action", 11, AMB, 500)
    b += t(72, sy + 61, "Claude wants to", 11.5, T2)
    b += t(24, sy + 104, "Send a message", 19, T1, 500, ls=-0.2)
    # detail box
    dy = sy + 122
    b += r(24, dy, 312, 112, 14, BG, LINE)
    det = [("App", "Messages"), ("To", "Arif"), ("Text", "“Running 10 min late, see you at 8.”")]
    for i, (k, v) in enumerate(det):
        yy = dy + 28 + i * 30
        b += t(40, yy, k, 11, T2) + t(84, yy, v, 11.5, T1)
    b += t(24, dy + 136, "Reason given:", 11, T3)
    b += t(24, dy + 153, "“You asked me to tell Arif you’re late.”", 11.5, T2)
    # buttons equal width
    by = dy + 178
    b += btn(24, by, 152, 48, "Deny", "ghost", None, 13.5)
    b += btn(184, by, 152, 48, "Allow once", "primary", None, 13.5)
    b += t(W / 2, by + 74, "Denies by itself in 0:42 if you do nothing", 10.5, T3, anchor="middle")
    return svg(b, "06-approval-popup")

def notification():
    b = f'<rect width="{W}" height="{H}" fill="#F1F1EE"/>'
    b += statusbar(control=True)
    b += t(24, 72, "Wed, Dec 18", 12, T2)
    # quick tiles placeholder row (equal)
    for i in range(4):
        x = 24 + i * 80
        b += r(x, 88, 72, 52, 16, SURF, None)
    icons = ["wifi", "bell", "lock", "battery"]
    for i, n in enumerate(icons):
        b += ic(n, 24 + i * 80 + 26, 104, 20, T3, 1.3)
    # notification card
    y = 160
    b += r(16, y, 328, 150, 22, SURF, None)
    b += r(32, y + 16, 26, 26, 8, ACC_BG, None) + ic("pointer", 36, y + 20, 18, ACC, 1.4)
    b += t(68, y + 34, f"{APP_NAME}  ·  now", 11, T2)
    b += t(32, y + 66, "Claude is controlling this phone", 13, T1, 500)
    b += t(32, y + 85, "Control turns off in 27 min", 11.5, T2)
    b += ln(32, y + 102, 328, y + 102, LINE2)
    b += btn(32, y + 110, 140, 30, "Stop", "danger", "stop", 12)
    b += btn(188, y + 110, 140, 30, "View only", "ghost", "eye", 12)
    # second quieter notification
    y = 324
    b += r(16, y, 328, 64, 22, SURF, None)
    b += r(32, y + 19, 26, 26, 8, LINE2, None) + ic("send", 36, y + 23, 18, T2, 1.3)
    b += t(68, y + 30, "Messages  ·  2 min", 11, T2)
    b += t(68, y + 47, "Arif: Are you coming tonight?", 12, T1)
    # caption
    b += t(W / 2, 430, "Stop works even if the app is closed.", 11, T2, anchor="middle")
    b += t(W / 2, 447, "The indicator at the top shows while Control is on.", 11, T2, anchor="middle")
    return svg(b, "07-notification")

if __name__ == "__main__":
    for f in (home, connect, permissions, activity, settings, popup, notification):
        print(f())
