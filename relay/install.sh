#!/usr/bin/env bash
# TapPilot relay installer for Ubuntu (run as root from the folder that holds these files).
#
#   RELAY_DOMAIN=relay.yourdomain.com bash install.sh
#
# What it does: backup first, then its own folder /opt/tappilot-relay, its own
# system user, its own port 8792 (localhost only), its own systemd unit and its
# own nginx site file. It never edits other sites, DNS or firewall rules.
# Options: SKIP_NGINX=1 to leave nginx alone.
set -euo pipefail

SRC="$(cd "$(dirname "$0")" && pwd)"
BASE=/opt/tappilot-relay
APP="$BASE/app"
NGINX_SITE=/etc/nginx/sites-available/tappilot-relay
UNIT=/etc/systemd/system/tappilot-relay.service
STAMP="$(date +%Y%m%d-%H%M%S)"
BACKUP_DIR=/var/backups/tappilot
DOMAIN="${RELAY_DOMAIN:-}"

[ "$(id -u)" = 0 ] || { echo "Run as root (sudo)."; exit 1; }
[ -n "$DOMAIN" ] || { echo "Set RELAY_DOMAIN, e.g. RELAY_DOMAIN=relay.example.com bash install.sh"; exit 1; }
echo "$DOMAIN" | grep -Eq '^[a-z0-9.-]+\.[a-z]{2,}$' || { echo "RELAY_DOMAIN looks wrong: $DOMAIN"; exit 1; }
case "$DOMAIN" in *pixfern*) echo "Refusing: pixfern is off limits."; exit 1;; esac

echo "== 1/7 Backup"
mkdir -p "$BACKUP_DIR"
TO_SAVE=()
for p in "$BASE" "$NGINX_SITE" "$UNIT"; do [ -e "$p" ] && TO_SAVE+=("$p"); done
if [ ${#TO_SAVE[@]} -gt 0 ]; then
  tar -czf "$BACKUP_DIR/tappilot-$STAMP.tar.gz" "${TO_SAVE[@]}"
  echo "   saved $BACKUP_DIR/tappilot-$STAMP.tar.gz"
else
  echo "   nothing to back up (first install)"
fi

echo "== 2/7 Packages"
apt-get install -y -qq python3 python3-venv >/dev/null

echo "== 3/7 User and folders"
id tappilot >/dev/null 2>&1 || useradd --system --home "$BASE" --shell /usr/sbin/nologin tappilot
mkdir -p "$APP" "$BASE/data"
for f in app.py cli.py config.py mcp_server.py oauth.py phone_hub.py security.py store.py timings.py requirements.txt .env.example test_relay.py; do
  install -m 0644 "$SRC/$f" "$APP/$f"
done
install -m 0644 "$SRC/../VERSION" "$APP/VERSION"
if [ ! -f "$APP/.env" ]; then
  sed "s#https://relay.example.com#https://$DOMAIN#" "$SRC/.env.example" > "$APP/.env"
fi
chown -R root:tappilot "$APP"; chmod 0750 "$APP"; chmod 0640 "$APP/.env"
chown -R tappilot:tappilot "$BASE/data"; chmod 0700 "$BASE/data"

echo "== 4/7 Python packages"
[ -x "$BASE/venv/bin/python" ] || python3 -m venv "$BASE/venv"
"$BASE/venv/bin/pip" install -q --upgrade pip
"$BASE/venv/bin/pip" install -q -r "$APP/requirements.txt"

echo "== 5/7 Service"
install -m 0644 "$SRC/tappilot-relay.service" "$UNIT"
systemctl daemon-reload
systemctl enable --now tappilot-relay
systemctl restart tappilot-relay
sleep 2
curl -fsS http://127.0.0.1:8792/healthz && echo || { echo "Relay did not start:"; journalctl -u tappilot-relay -n 30 --no-pager; exit 1; }

echo "== 6/7 nginx"
if [ "${SKIP_NGINX:-0}" = 1 ]; then
  echo "   skipped (SKIP_NGINX=1)"
elif command -v nginx >/dev/null; then
  if [ -f "$NGINX_SITE" ] && grep -q "listen 443" "$NGINX_SITE"; then
    echo "   site file already has HTTPS (certbot); left as is"
  else
    sed "s/RELAY_DOMAIN/$DOMAIN/" "$SRC/nginx-tappilot.conf" > "$NGINX_SITE.new"
    mv "$NGINX_SITE.new" "$NGINX_SITE"
    ln -sf "$NGINX_SITE" /etc/nginx/sites-enabled/tappilot-relay
    if nginx -t 2>/dev/null; then
      systemctl reload nginx
      echo "   nginx site added for $DOMAIN"
    else
      echo "   nginx test failed, removing only the TapPilot site again"
      rm -f /etc/nginx/sites-enabled/tappilot-relay "$NGINX_SITE"
      nginx -t
      exit 1
    fi
  fi
else
  echo "   nginx not found; skipped"
fi

echo "== 7/7 Done"
echo "Next: point DNS for $DOMAIN to this server, then run:  certbot --nginx -d $DOMAIN"
echo "Phone setup code (valid 10 minutes):"
sudo -u tappilot env TAPPILOT_ENV_FILE="$APP/.env" "$BASE/venv/bin/python" "$APP/cli.py" phone-code
