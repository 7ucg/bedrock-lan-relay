# Bedrock LAN Relay

Android app that shows Minecraft Bedrock servers as **LAN games** (Friends → LAN Games) on consoles and other devices in
the same Wi-Fi or hotspot. Open source, MIT license. It has two modes:

- **Console mode (current consoles, Bedrock 26.60+).** These consoles discover LAN games only via **NetherNet** (UDP 7551),
  and a LAN join carries no Microsoft identity. The app therefore bundles
  [NetherNetProxy](https://github.com/FlowLabsWorks/NetherNetProxy) (MIT, built from source, see `native/`): the console
  joins the LAN entry, gets a *Transfer* packet and then connects to your real server itself, signing in with its own
  account. No game traffic passes through the phone. Requirements: the server speaks NetherNet signaling (Geyser or Bedrock
  Dedicated Server 26.50+), and since 26.70 consoles need **HTTPS** with a publicly trusted certificate for the host name.
  The app finds out by itself which way works: it tries HTTPS, then HTTP, and re-checks every 30 seconds. A server that has
  no usable HTTPS (plain HTTP, or only an IP address) is joined through a **bridge**: a small service with a valid certificate
  that gives the server a name and relays only the sign-in messages; the game itself still runs directly. A bridge is preset
  (free to use, no account; it learns the server address and the time of the request) and can be replaced or switched off in
  the settings. Server operators who want console players without a bridge need HTTPS with a certificate for their host name.
  Tested with a PS5 (1.26.71) and Geyser behind Caddy.
  The app is only needed to **join**: once you are on the server, the game runs directly between console and server, so you stay connected even if the app is
  stopped or the phone is off. Setup, running your own server for consoles and running your own bridge: [docs/SELF-HOSTING.md](docs/SELF-HOSTING.md)
  ([Deutsch](docs/SELBST-HOSTEN.md)); the bridge source is in [`bridge/`](bridge/).
- **Classic mode (RakNet).** Answers RakNet pings on UDP 19132 and forwards the packets. Only useful for older clients that
  still look for RakNet LAN games; untested on real hardware.

## How it works

- The console broadcasts a RakNet ping to UDP 19132. For every reachable server the app answers with its own pong, sent from a
  separate UDP port of the phone (name, GUID and port rewritten), so each server is its own list entry.
- When the console joins an entry, that route forwards all UDP packets to the real server and back (one socket per client,
  16 clients per server, only private/local sender addresses are accepted).
- Servers are probed every 4 seconds (latency, players, online state) and only announced while they answer.
- A foreground service (wake lock, Wi-Fi lock, multicast lock, watchdog, boot/update restart) keeps it running with the screen
  off. The screen can optionally stay on while the app is open.

## Build

The console mode needs the helper binary first (needs `git` and Go 1.25+; arm64 only):

```bash
native/build.sh                      # builds NetherNetProxy for Android into app/src/main/jniLibs/
```

Without it the app still builds and runs; the console mode is then shown as unavailable.

```bash
./gradlew test assembleRelease      # APK: app/build/outputs/apk/release/app-release.apk (debug-signed)
MC_LIVE=host ./gradlew testDebugUnitTest   # optional live ping through the relay (not used by default)
```

Requires the Android SDK (compileSdk 37), JDK 17+. UI: Jetpack Compose + Material 3, English and German.

## Third-party code

`native/` builds NetherNetProxy (MIT, © FlowLabsWorks, commit `2dd77a2`) with two small additions: `dns_override.go`
(DNS server from the app, since Android has no resolv.conf) and `local-ips.patch` (local addresses from the app, since
Android forbids apps to list network interfaces). Its licence is in `native/LICENSE.NetherNetProxy`.

## Limits

- Phone and consoles must share one network; client isolation on the router/hotspot blocks discovery.
- Console mode needs a NetherNet server, with HTTPS and a certificate for the host name (see above) and a 64-bit ARM phone. Two proxies in one network (for
  example this app and another NetherNetProxy) show the server twice in the LAN list.
- Classic mode serves only clients that still use RakNet LAN discovery.
- A website cannot do this: browsers cannot send UDP or broadcast packets.
