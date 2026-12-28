#!/bin/bash
# Установка на Ubuntu. Обновление потом: plux-update
set -e
apt-get update -qq && apt-get install -y -qq python3 caddy git >/dev/null
[ -d /opt/plux-repo ] || git clone --depth 1 https://github.com/stikovrustam-png/plux-mobile.git /opt/plux-repo
cat > /usr/local/bin/plux-update <<'UPD'
#!/bin/bash
set -e
git -C /opt/plux-repo pull --ff-only
install -D -m 644 /opt/plux-repo/server/server.py /opt/plux/server.py
systemctl restart plux
echo Обновлено
UPD
chmod +x /usr/local/bin/plux-update
id plux >/dev/null 2>&1 || useradd -r -s /usr/sbin/nologin plux
install -d -o plux -g plux -m 700 /var/lib/plux
install -D -m 644 /opt/plux-repo/server/server.py /opt/plux/server.py
[ -f /etc/plux.env ] || echo 'GOOGLE_CLIENT_ID=' > /etc/plux.env
cat > /etc/systemd/system/plux.service <<UNIT
[Unit]
After=network.target
[Service]
User=plux
EnvironmentFile=/etc/plux.env
ExecStart=/usr/bin/python3 /opt/plux/server.py
Restart=always
[Install]
WantedBy=multi-user.target
UNIT
cat > /etc/caddy/Caddyfile <<'CADDY'
94-232-43-192.sslip.io {
	handle_path /files/* {
		root * /opt/plux-repo/cache
		file_server
	}
	handle {
		reverse_proxy 127.0.0.1:8080
	}
}
CADDY
systemctl daemon-reload
systemctl enable plux caddy >/dev/null 2>&1
systemctl restart plux caddy
sleep 6
curl -sS https://94-232-43-192.sslip.io/online; echo
curl -sS -o /dev/null -w "файлы: %{http_code}\n" https://94-232-43-192.sslip.io/files/manifest.json
