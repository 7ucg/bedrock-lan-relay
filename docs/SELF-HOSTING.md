# Self-hosting: your own bridge and your own server for consoles

[Deutsche Version](SELBST-HOSTEN.md)

This guide shows how to (1) set up the app, (2) make your **own small Minecraft server** reachable for consoles, and (3) run **your own bridge** instead of the preset one.

## Background

Consoles (PlayStation, Xbox, Switch) on Bedrock 26.60 or newer only look for LAN games via NetherNet and, after joining, connect
**over HTTPS to a host name whose certificate is publicly trusted**. Bare IPs and HTTP-only servers are refused.

- If your server has **HTTPS with a host name** (part 2), the console connects directly. No bridge needed.
- Otherwise a **bridge** helps: a small service with a valid certificate that gives the server a name under its domain and relays only the small sign-in messages.
  **The game itself still runs directly** between console and server, not through the bridge.

**The app is only needed to join.** Once you are on a server through the LAN list, the connection runs directly between console and server. You stay in the game
even if you close the app, switch the phone off or the bridge goes down. Phone, app and bridge are needed again only for the **next join**, for example after leaving
or after a dropped connection.

The app uses a public bridge by default (free, no account). It learns the server address and the time of the request, nothing else.
You only need your own bridge (part 3) if you want to be independent.

## Part 1: set up the app

1. Install the APK (see the README, "Build") and start it. The console feature needs a 64-bit ARM phone.
2. **Add a server:** a name (free text, shown in the LAN list), address and port (default 19132). A **host name** (`play.example.com`) is best; a bare **IP** only works
   if the server speaks HTTP signaling, and then through the bridge.
3. Keep **Console mode** on (default) and press **Start**.
4. Under "Reliability" turn off battery optimisation and allow notifications.
5. After joining you may close the app or press **Stop**: the game keeps running. You need the app again only to join again.
6. Check the server's card: "visible in the LAN list" (direct) or "… joining via your bridge". "No NetherNet answer" means the server does not speak NetherNet
   signaling, is unreachable, or needs its host name instead of the IP.
7. On the console: Minecraft → Friends → **LAN games**. The entry is called **"name from the app · server name"**. Phone and console must be on the same Wi-Fi
   (no guest network with client isolation).
8. **Change the bridge:** card "Bridge (optional)". Enter `https://bridge.yourdomain.com` and **Save** (part 3). An empty field turns the bridge off.

## Part 2: make your own small server reachable for consoles (no bridge)

You need: a server running **Geyser** (2.12 or newer, built-in NetherNet signaling) or the Bedrock Dedicated Server (26.50+), a **domain** (or subdomain) and a
**publicly trusted certificate** for it (for example Let's Encrypt through Caddy).

1. Point the domain at the server's public IP (DNS A record, **not** behind a proxy that does not know the port).
2. Put a reverse proxy (Caddy) in front of the signaling: it terminates TLS on the signaling port (TCP, default 19132) and forwards to Geyser. The port must be reachable
   from outside **over TCP**, in addition to UDP 19132 for the game.
3. In Geyser set `signaling-trusted-proxies` to the proxy's address and put the server's public address into `advertise-addresses` (the UDP game port) so the console finds the
   media connection. The exact options are in the Geyser documentation ([Preparing for NetherNet](https://geysermc.org/crp/blog/preparing-for-nethernet)).
4. Check: `curl -s https://play.example.com:19132/v1/join` must return JSON with the field `"protocol"`. Then enter the host name in the app.

A server with only HTTP signaling can be reached through the bridge without any certificate (part 3 or the preset bridge).

## Part 3: run your own bridge

**Requirements:** a small Linux server (1 vCPU and 512 MB RAM are plenty; traffic is tiny) with a public IP, a **domain on Cloudflare** (the free plan is enough),
**Caddy 2** and Go 1.25 to build. The source is in [`bridge/`](../bridge/).

1. **DNS at Cloudflare:** a record `*` (type A) pointing at the server's IP, **proxy on** (orange cloud). It covers `bridge.yourdomain.com` and all target names.
   With a grey cloud the server's IP is public in DNS.
2. **Certificate:** Cloudflare → SSL/TLS → mode **Full (strict)**; under "Origin Server" create an origin certificate for `*.yourdomain.com` and `yourdomain.com`.
   Save as `/etc/caddy/certs/cf-origin-cert.pem` and `cf-origin-key.pem` (owner `caddy`, key `chmod 600`).
3. **Build:**
   ```bash
   cd bridge && go test ./... && CGO_ENABLED=0 go build -o bridge-manager .
   ```
4. **Install** (as root; creates the user, service, Caddy block and firewall rules):
   ```bash
   sudo DOMAIN=yourdomain.com ./install.sh
   ```
   The bridge runs as its own unprivileged service and listens on `127.0.0.1:8480` only. Target names live on port **8443** (one of the six HTTPS ports Cloudflare proxies;
   change with `PORT=…`). Caddy needs its admin interface (default `localhost:2019`).
5. **Test:**
   ```bash
   curl -s -X POST https://bridge.yourdomain.com/bridge -d '{}'                     # expected: 400
   curl -s -X POST https://bridge.yourdomain.com/bridge \
     -d '{"ip":"<IP of a server with HTTP signaling>","scheme":"http","port":19132,"signalingPort":19132}'
   # answer {"host":"t-….yourdomain.com","port":8443}; then:  curl -s https://t-….yourdomain.com:8443/v1/join
   ```
6. **In the app:** card "Bridge" → `https://bridge.yourdomain.com` → Save.

**What the bridge does and does not do**

- Anyone may request a target anonymously; limits per sender (30 requests/minute, 10 new targets/hour, IPv6 per /64), at most 500 targets; unused targets are removed after 30 days.
- Before creating a target it checks that the target really speaks NetherNet signaling (`GET /v1/join` with a JSON field `protocol`). Private, local and its own addresses are refused.
  HTTPS targets need a host name (certificate check).
- Only `GET /v1/join` and `POST /v1/join/<id>` (SDP, at most 1 MiB) are passed on. Responses from foreign servers lose their cookies and get a sandboxing content policy.
- Port 8443 is open in the firewall for Cloudflare addresses only; the API site answers 403 without Cloudflare.
- Your own server behind a tunnel can be exposed with `-map <public-ip>:19132=<internal-address>:19132` (HTTP only, that port only).
- The server's own addresses (network interfaces) are refused as targets. If the public IP is **not** on an interface (NAT on some clouds such as AWS or Oracle), pass it: `sudo DOMAIN=… DENY=<public-ip> ./install.sh`.
- Cookies and credentials of the request are not passed to the target. **Recommendation:** run the bridge on a **dedicated domain** on which no other site sets cookies (not under your website's domain), otherwise it shares cookie scope and trust with foreign servers.
- **There is no block list.** If you run the bridge publicly, take abuse reports seriously and remove the service or single targets if needed
  (delete the entry from `/var/lib/bridge-manager/state.json`, restart the service).

**Operation:** logs with `journalctl -u bridge-manager`; they contain no target addresses. Update: build the new binary, copy it to `/opt/bridge-manager/bridge-manager`, `systemctl restart bridge-manager`.
At start the service rewrites the Caddy configuration; after a Caddy reload it restores it within a minute.

## Troubleshooting

- **Card says "no NetherNet answer":** check the server with `curl -s http://host:19132/v1/join` (and `https://`). The answer must be JSON with `protocol`.
- **Entry missing in the LAN list:** same Wi-Fi? Leave and reopen the list; is the relay started in the app?
- **Console fails with error 115 after joining:** it got an IP or a name without a valid certificate; use a host name or turn the bridge on.
