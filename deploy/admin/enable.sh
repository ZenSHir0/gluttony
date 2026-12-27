#!/bin/bash
set -euo pipefail
export PATH=/usr/sbin:/usr/bin:/sbin:/bin
cd /opt/gluttony/deploy/admin
[[ $EUID == 0 && ${1:-} =~ ^[1-9][0-9]{0,15}$ && -s /etc/gluttony/telegram.token ]] || {
    echo 'Usage: sudo bash /opt/gluttony/deploy/admin/enable.sh TELEGRAM_ID'; exit 1;
}
python3 -I -B -c 'import sqlite3, ssl, socket, runpy; runpy.run_path("gateway.py")'
if ! id gluttonygw >/dev/null 2>&1; then
    useradd --system --user-group --home-dir /var/lib/gluttonygw --no-create-home --shell /usr/sbin/nologin gluttonygw
fi
umask 077
printf 'GLUTTONY_ADMIN_ID=%s\n' "$1" > /etc/gluttony/admin.env
install -m 644 gluttony-gateway.service gluttony-action@.service gluttony-action@.path /etc/systemd/system/
install -D -m 644 gateway.conf /etc/systemd/system/gluttony.service.d/gateway.conf
systemctl daemon-reload
systemctl enable gluttony-gateway.service
systemctl stop gluttony.service
systemctl restart gluttony-gateway.service
systemctl start gluttony.service
echo 'Send /admin in your private Telegram chat.'
