#!/usr/bin/env bash
# Install the XMP login bot as a persistent Ubuntu systemd user service.
set -euo pipefail

root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
service_dir="$HOME/.config/systemd/user"
data="$root/telegram-server/data"

if [[ ! -s "$root/.env" || ! -s "$data/login.pem" ]]; then
    printf '%s\n' 'Transfer the existing .env and telegram-server/data/login.pem before starting the bot.' >&2
    exit 1
fi

chmod 600 "$root/.env" "$data/login.pem"
python3 -m venv "$root/telegram-server/.venv"
"$root/telegram-server/.venv/bin/python" -m pip install -r "$root/telegram-server/requirements.txt"
mkdir -p "$service_dir"
cat > "$service_dir/xmp-telegram.service" <<EOF
[Unit]
Description=XMP Telegram login bot
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
WorkingDirectory=$root
ExecStart=$root/telegram-server/.venv/bin/python -u $root/telegram-server/server.py
Restart=on-failure
RestartSec=5
UMask=0077
NoNewPrivileges=yes
PrivateTmp=yes

[Install]
WantedBy=default.target
EOF

systemctl --user daemon-reload
systemctl --user enable xmp-telegram.service
printf '%s\n' 'Service enabled. After stopping the previous bot instance, use:'
printf '%s\n' '  sudo loginctl enable-linger "$(id -un)"'
printf '%s\n' '  systemctl --user start xmp-telegram.service'
printf '%s\n' '  journalctl --user -u xmp-telegram.service -n 20 --no-pager'
