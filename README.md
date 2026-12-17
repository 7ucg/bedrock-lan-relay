# Bedrock LAN Relay

Android app that shows one or more Minecraft Bedrock servers as **LAN games** to clients that discover LAN games via
**RakNet** (UDP 19132). Open source, MIT license.

> **Consoles on current Bedrock (26.60 and newer) do not use RakNet any more.** They discover LAN games only via NetherNet
> (UDP 7551), and a LAN join carries no Microsoft identity, so a plain relay cannot work. This app therefore does **not**
> help on current consoles. Tested on a PS5 with Bedrock 1.26.71: it works with
> [NetherNetProxy](https://github.com/FlowLabsWorks/NetherNetProxy), which lets the console join a LAN entry and then
> transfers it to the real server, where it signs in with its own identity (the server needs HTTPS in front of its
> signaling, see that project). Use this app only for older clients that still look for RakNet LAN games.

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
- **Current consoles (Bedrock 26.60+) are not served**, see the note at the top: they use NetherNet, not RakNet. Only
  clients that still discover LAN games via RakNet are served; that is untested on real hardware.
- A website cannot do this: browsers cannot send UDP or broadcast packets.
