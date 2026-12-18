#!/bin/bash
# Installs the bridge on a small Linux server (systemd, Caddy 2). See docs/SELF-HOSTING.md.
# Run as root:  DOMAIN=example.com ./install.sh        (optional: PORT=8443 BIN=./bridge-manager)
# What it does: system user "bridge-mgr", systemd service (listens on 127.0.0.1:8480 only), Caddy site "bridge.$DOMAIN" that only
# accepts Cloudflare addresses, firewall rules (ufw, if present) for the bridge port from Cloudflare ranges only.
# It does NOT create DNS records or the Cloudflare origin certificate: see the guide, steps 1 and 2.
set -eu
DOMAIN="${DOMAIN:?set DOMAIN, for example DOMAIN=example.com}"
PORT="${PORT:-8443}"          # must be a port Cloudflare proxies over HTTPS: 443, 2053, 2083, 2087, 2096 or 8443
BIN="${BIN:-./bridge-manager}"
CERT="${CERT:-/etc/caddy/certs/cf-origin-cert.pem}"
KEY="${KEY:-/etc/caddy/certs/cf-origin-key.pem}"
CADDYFILE="${CADDYFILE:-/etc/caddy/Caddyfile}"
DENY="${DENY:-}"             # public IP of this server if it is NOT on a network interface (NAT on some clouds), e.g. DENY=203.0.113.5

[ "$(id -u)" = 0 ] || { echo "run as root"; exit 1; }
[ -x "$BIN" ] || { echo "binary $BIN missing: cd bridge && CGO_ENABLED=0 go build -o bridge-manager ."; exit 1; }
[ -s "$CERT" ] && [ -s "$KEY" ] || { echo "origin certificate $CERT / $KEY missing (guide, step 2)"; exit 1; }
command -v caddy >/dev/null || { echo "Caddy is not installed"; exit 1; }
CF4=$(curl -fsS -m 15 https://www.cloudflare.com/ips-v4) && CF6=$(curl -fsS -m 15 https://www.cloudflare.com/ips-v6) || { echo "cannot fetch the Cloudflare address ranges"; exit 1; }
CFALL=$(echo "$CF4 $CF6" | tr '\n' ' ' | xargs)

id bridge-mgr >/dev/null 2>&1 || useradd --system --no-create-home --shell /usr/sbin/nologin bridge-mgr
install -d -o root -g root /opt/bridge-manager
install -m 0755 -o root -g root "$BIN" /opt/bridge-manager/bridge-manager
install -d -m 0750 -o bridge-mgr -g bridge-mgr /var/lib/bridge-manager
cat > /etc/systemd/system/bridge-manager.service <<UNIT
[Unit]
Description=Bridge manager (names with a valid certificate for console signaling)
After=network-online.target caddy.service
Wants=network-online.target

[Service]
User=bridge-mgr
ExecStart=/opt/bridge-manager/bridge-manager -domain $DOMAIN -port $PORT -origin-cert $CERT -origin-key $KEY${DENY:+ -deny $DENY}
Restart=always
RestartSec=5
NoNewPrivileges=yes
ProtectSystem=strict
ProtectHome=yes
PrivateTmp=yes
ReadWritePaths=/var/lib/bridge-manager

[Install]
WantedBy=multi-user.target
UNIT

BK="$CADDYFILE.bak-bridge"
cp -p "$CADDYFILE" "$BK"
if ! grep -q "bridge.$DOMAIN {" "$CADDYFILE"; then
  cat >> "$CADDYFILE" <<BLK

# bridge API (only reachable through Cloudflare)
bridge.$DOMAIN {
	@notcf not remote_ip $CFALL
	respond @notcf 403
	reverse_proxy 127.0.0.1:8480
}
BLK
fi
if ! caddy validate --config "$CADDYFILE" --adapter caddyfile >/dev/null 2>&1; then
  echo "Caddyfile invalid, restoring the backup"; cp -p "$BK" "$CADDYFILE"; exit 1
fi
if command -v ufw >/dev/null; then
  for r in $CF4 $CF6; do ufw allow proto tcp from "$r" to any port "$PORT" comment 'bridge (Cloudflare)' >/dev/null; done
fi
systemctl daemon-reload
systemctl reload caddy
systemctl enable --now bridge-manager
sleep 3
systemctl is-active bridge-manager
echo "done. Test: curl -s -X POST https://bridge.$DOMAIN/bridge -d '{}'   (expected: a 400 answer)"
