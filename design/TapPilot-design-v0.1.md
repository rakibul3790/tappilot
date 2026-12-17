# TapPilot design v0.1 (Phase 0, Dec 18 2026)

App name lives in one config value (APP_NAME). Relay domain is a placeholder: relay.example.com.
Mockups: png/01..07 (source: make_mockups.py, svg/).

## Architecture
AI (Claude etc.) -> https://relay.example.com/mcp (MCP Streamable HTTP over HTTPS)
-> relay on existing VPS (Python, official MCP SDK + FastAPI, systemd, nginx reverse proxy)
-> WebSocket over TLS; the phone dials out and stays connected
-> Android app (Kotlin, minSdk 30 / Android 11): foreground service + Accessibility Service.
Relay never stores screenshots; passes them through only.

## Tools and tiers
View: device_status, screenshot (resized/compressed), get_screen, list_apps, get_notifications (Phase 2, needs Notification access).
Normal: tap (element id first, coordinate fallback), tap_text, long_press, swipe, scroll, type_text, press_key, open_app, open_url, wait_for_text, clipboard_get/set (Phase 2).
Important (same tools, popup every time): send, delete, install/uninstall, settings changes, share/upload, pay/buy/order.
  Detection = AI declares intent + app checks target words/ids (English + Bangla) + known apps/screens (Play Store, Settings, shop apps). Not 100%.
Never: password fields (masked, typing blocked), PIN/OTP screens, banking/payment apps (editable list), biometric prompts.

## Auth
Main: OAuth 2.1 with DCR + CIMD on the relay (Claude web/desktop/mobile/Claude Code support this by default).
Sign-in page asks for the one-time code shown in the app, then Allow on the phone with the AI's name.
Fallback: per-AI access key (Authorization header) for clients without OAuth. Claude's static header option is beta for limited orgs only.
Tokens hashed on server; phone device token in Android Keystore; refresh tokens rotate.

## Reliability
Reconnect backoff 1,2,4..60 s, instant on network return; heartbeat 25 s.
Command id + timeout (15 s default); duplicate id returns earlier result; expired commands never run; relay keeps no queue.
Phone offline -> immediate "phone offline". Locked -> "phone locked".
Boot: BOOT_COMPLETED starts service and reconnects; mode returns to Off (proposed).
Onboarding: Unrestricted battery, Allow restricted settings (Android 13+ sideload).

## Phases
0 design (this). 1 MVP: relay + app, pairing, OAuth+key, status, screenshot, get_screen, tap/tap_text, swipe/scroll, type_text, press_key, open_app, modes, popup, kill switch, log, auto-off, reboot recovery; test on S24 Ultra vs 9 acceptance tests.
VPS deploy: backup first, own folder /opt/tappilot-relay, own port, own nginx site file; each nginx/systemd/DNS change needs his yes; pixfern and other sites untouched.
2: notifications, clipboard, files, contacts/calendar, volume/brightness/flashlight. 3: only if he asks.
