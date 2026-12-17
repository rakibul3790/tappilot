# TapPilot relay — install notes (for whoever runs the VPS commands)

Rules from the owner: backup first; own folder, own port, own nginx site only; never touch other
sites (pixfern.com especially); every nginx/systemd/DNS change needs the owner's yes.

1. DNS: A record `relay.<domain>` -> VPS IP (owner's yes needed).
2. Copy all files of this folder to the VPS, e.g. `/root/tappilot-install/`.
3. `cd /root/tappilot-install && RELAY_DOMAIN=relay.<domain> bash install.sh`
   - backup of any earlier TapPilot files -> `/var/backups/tappilot/tappilot-<time>.tar.gz`
   - system user `tappilot`, app in `/opt/tappilot-relay/app`, venv `/opt/tappilot-relay/venv`,
     data `/opt/tappilot-relay/data` (SQLite, hashes only)
   - systemd unit `tappilot-relay` on 127.0.0.1:8792, checks `/healthz`
   - nginx site `/etc/nginx/sites-available/tappilot-relay` (port 80); `nginx -t` must pass or the
     site file is removed again. `SKIP_NGINX=1` leaves nginx alone.
   - prints the phone setup code at the end
4. HTTPS: `certbot --nginx -d relay.<domain>` (keeps WebSocket settings).
5. Check: `curl https://relay.<domain>/healthz` -> `{"ok":true,...}`

Owner commands:
```
C="sudo -u tappilot env TAPPILOT_ENV_FILE=/opt/tappilot-relay/app/.env /opt/tappilot-relay/venv/bin/python /opt/tappilot-relay/app/cli.py"
$C phone-code     # new one-time setup code for the phone
$C status         # paired phone and AIs
$C revoke AI_ID   # remove an AI
$C add-client CLIENT_ID REDIRECT_URI NAME   # AI app with a fixed client_id (no auto sign-up), e.g. Muse
$C clients        # list fixed clients
$C remove-client CLIENT_ID
```
Fixed clients: the redirect URI must be https and is matched exactly. Sign-in still needs the 6-digit code from the phone and Allow on the phone, so a known client_id alone gets nobody in.
Logs: `journalctl -u tappilot-relay -f`. Tests (optional): `/opt/tappilot-relay/venv/bin/pip install pytest && cd /opt/tappilot-relay/app && ../venv/bin/python -m pytest -q`.

Undo: `systemctl disable --now tappilot-relay; rm /etc/systemd/system/tappilot-relay.service /etc/nginx/sites-enabled/tappilot-relay /etc/nginx/sites-available/tappilot-relay; nginx -t && systemctl reload nginx`. The backup tar has the earlier state.
