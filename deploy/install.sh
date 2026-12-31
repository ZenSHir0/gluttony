#!/bin/bash
set -euo pipefail
export PATH=/usr/sbin:/usr/bin:/sbin:/bin
site=/etc/nginx/sites-available/ruccola
snippet=/etc/nginx/snippets/gluttony-downloads.conf

render() {
    awk -v snippet="$snippet" '
      /^[ \t]*listen[ \t]+127[.]0[.]0[.]1:9443[ \t]+ssl;/ {
        count++
        print
        print "    include " snippet ";"
        next
      }
      { print }
      END { if (count != 1) exit 1 }
    ' "$1"
}

if [[ "${1:-}" == "--render" ]]; then render "$2"; exit; fi
[[ $EUID -eq 0 ]] || { echo "Run using sudo bash deploy/install.sh install"; exit 1; }
[[ "${1:-}" == install && "$(uname -m)" == x86_64 ]] || exit 1
cd "$(dirname "$0")/.."
plugin=bin/plugins/metadata/yt_dlp_plugins/extractor/metadata.py
[[ -f gluttony.jar && -x bin/ffmpeg && -x bin/yt-dlp && -s "$plugin" ]]
[[ "$(readlink -f /etc/nginx/sites-enabled/ruccola)" == "$site" ]]
nginx -t
if [[ -f "$snippet" ]] && ! grep -Fqx "    include $snippet;" "$site"; then
    echo "Existing unmanaged $snippet, stopping"; exit 1
fi
if [[ -e /var/www/ruccola/d ]] || grep -Eq '^[[:space:]]*location.* /d/' "$site"; then
    echo "Existing /d/ route, stopping"; exit 1
fi
if ! systemctl is-active --quiet gluttony && [[ -n "$(ss -H -ltn 'sport = :8080')" ]]; then
    echo "Port 8080 is busy"; exit 1
fi
backup=$(mktemp -d /var/backups/gluttony.XXXXXXXX)
echo "Backup: $backup"
cp -a "$site" "$backup/ruccola"
if [[ -f "$snippet" ]]; then cp -a "$snippet" "$backup/downloads.conf"; fi
if grep -Fqx "    include $snippet;" "$site"; then
    cp "$site" "$backup/candidate"
else
    render "$site" > "$backup/candidate"
fi
if [[ ! -x /usr/lib/jvm/java-21-openjdk-amd64/bin/java || ! -x /usr/bin/curl || ! -s /etc/ssl/certs/ca-certificates.crt ]]; then
    apt-get update
    apt-get install -y openjdk-21-jre-headless ca-certificates curl
fi
/usr/lib/jvm/java-21-openjdk-amd64/bin/java -version
install -d -m 755 /opt/gluttony/{bin,deploy} /etc/nginx/snippets
bash deploy/quota.sh install
if [[ -f /etc/systemd/system/gluttony.service ]]; then
    cp -a /etc/systemd/system/gluttony.service "$backup/"
fi
if systemctl is-active --quiet gluttony; then systemctl stop gluttony; fi
install -m 644 gluttony.jar API.md /opt/gluttony/
install -m 644 bot-messages.properties /opt/gluttony/bot-messages.properties.example
install -m 755 bin/yt-dlp bin/ffmpeg /opt/gluttony/bin/
install -D -m 644 "$plugin" "/opt/gluttony/$plugin"
install -m 644 deploy/{README.md,telegram.conf,gluttony.service,downloads.conf,quota.sh,var-lib-gluttonyquota-data.mount} /opt/gluttony/deploy/
install -d -m 755 /opt/gluttony/deploy/admin
install -m 644 deploy/admin/{enable.sh,gateway.py,gateway.conf,gluttony-gateway.service,gluttony-action@.service,gluttony-action@.path} /opt/gluttony/deploy/admin/
install -m 644 deploy/gluttony.service /etc/systemd/system/
if [[ -f /etc/systemd/system/gluttony.service.d/gateway.conf ]]; then
    install -m 644 deploy/admin/{gluttony-gateway.service,gluttony-action@.service,gluttony-action@.path} /etc/systemd/system/
    install -m 644 deploy/admin/gateway.conf /etc/systemd/system/gluttony.service.d/
    systemctl daemon-reload
    systemctl restart gluttony-gateway.service
fi
systemctl daemon-reload
systemctl enable --now gluttony
for attempt in {1..45}; do
    if curl -fs --max-time 2 http://127.0.0.1:8080/health | grep -q '"UP"'; then break; fi
    sleep 1
done
curl -fsS --max-time 3 http://127.0.0.1:8080/health | grep -q '"UP"' || {
    echo "Gluttony failed to start. Check sudo journalctl -u gluttony -b -n 400 --no-pager"; exit 1;
}
if curl -fsS --max-time 3 http://127.0.0.1:8080/health | grep -q '"FAILED"'; then
    echo "WARNING: API started but yt-dlp failed. See sudo journalctl -u gluttony -b --no-pager -g 'yt-dlp startup'"
fi
restore_nginx() {
    cp -a "$backup/ruccola" "$site"
    if [[ -f "$backup/downloads.conf" ]]; then
        cp -a "$backup/downloads.conf" "$snippet"
    else
        mv "$snippet" "$backup/rejected.conf" || true
    fi
    nginx -t && systemctl reload nginx
    echo "Restored site configuration from $backup"
}
trap restore_nginx ERR
install -m 644 deploy/downloads.conf "$snippet"
install -m 644 "$backup/candidate" "$site"
nginx -t
systemctl reload nginx
check_route() {
    local url="https://ruccola.site:9443/d/0000000000000000000000000000000000000000000"
    local headers
    for attempt in {1..5}; do
        if headers=$(curl --noproxy '*' -sSI --max-time 4 --resolve ruccola.site:9443:127.0.0.1 "$url") &&
            grep -q '^HTTP/.* 404' <<< "$headers" && grep -qi '^Cache-Control: .*no-store' <<< "$headers"; then
            return 0
        fi
        sleep 1
    done
    return 1
}
check_route
trap - ERR
echo "Gluttony ready. Check https://ruccola.site/ and follow deploy/README.md for Telegram."
