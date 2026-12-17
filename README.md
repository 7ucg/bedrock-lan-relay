# Bedrock LAN Relay

Android app that shows one or more Minecraft Bedrock servers as **LAN games** (Friends → LAN Games) on every console and
device in the same Wi-Fi or hotspot. Consoles cannot type in a server address; this app fills the LAN list for them
(similar in spirit to BedrockTogether / BedrockConnect). Open source, MIT license.

## How it works

- The console broadcasts a RakNet ping to UDP 19132. For every reachable server the app answers with its own pong, sent from a
  separate UDP port of the phone (name, GUID and port rewritten), so each server is its own list entry.
- When the console joins an entry, that route forwards all UDP packets to the real server and back (one socket per client,
  16 clients per server, only private/local sender addresses are accepted).
- Servers are probed every 4 seconds (latency, players, online state) and only announced while they answer.
- A foreground service (wake lock, Wi-Fi lock, multicast lock, watchdog, boot/update restart) keeps it running with the screen
  off. The screen can optionally stay on while the app is open.

## Build

```bash
./gradlew test assembleRelease      # APK: app/build/outputs/apk/release/app-release.apk (debug-signed)
MC_LIVE=host ./gradlew testDebugUnitTest   # optional live ping through the relay (not used by default)
```

Requires the Android SDK (compileSdk 37), JDK 17+. UI: Jetpack Compose + Material 3, English and German.

## Limits

- Phone and consoles must share one network; client isolation on the router/hotspot blocks discovery.
- **Current console builds do not use this.** Tested on a PS5 with Bedrock 1.26.71: it looks for LAN games only via
  NetherNet (UDP 7551) and sends nothing to 19132, so the RakNet answers of this app never reach it. A NetherNet
  responder makes the world appear, but the join offer carries no Microsoft identity, which Geyser requires (without it
  you would have to disable `validate-bedrock-login`, and with it Floodgate). Only clients that still discover LAN games
  via RakNet are served; that is untested on real hardware.
- A website cannot do this: browsers cannot send UDP or broadcast packets.
