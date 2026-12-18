package com.baron.mclan

import android.content.Context
import android.net.ConnectivityManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Konsolen-Modus: startet das mitgelieferte NetherNetProxy (libnnproxy.so, siehe native/). Aktuelle Konsolen suchen LAN-Spiele
 * nur noch per NetherNet (UDP 7551). Der Proxy zeigt die Server dort an, nimmt die Konsole kurz entgegen und schickt sie per
 * Transfer-Paket direkt zum Server, wo sie sich mit der eigenen Identitaet anmeldet. Der Spielverkehr laeuft nicht ueber das Handy.
 *
 * Ob ein Server HTTPS oder HTTP spricht, erkennt die App selbst (siehe [candidates]) und prueft das alle 30 Sekunden neu.
 * Hat ein Server kein direkt nutzbares HTTPS (nur HTTP oder reine IP), fragt die App bei der Bruecke einen Namen mit gueltigem Zertifikat an.
 */
class NnProxy(private val ctx: Context) {
    enum class State { ANNOUNCED, UNREACHABLE, JOINED }

    /** Ein erreichbarer Weg zum Server: Host und ob per HTTPS. */
    data class Target(val host: String, val https: Boolean)

    @Volatile private var running = false
    @Volatile private var process: Process? = null
    @Volatile private var servers: List<ServerEntry> = emptyList()
    @Volatile private var json = EMPTY
    private val resolved = ConcurrentHashMap<String, Target>()
    /** Server (Host:Port), die schon einmal per HTTPS geantwortet haben: von da an kein Rueckfall auf HTTP mehr (Schutz vor Downgrade), dauerhaft in [Config] gemerkt. */
    private val httpsSeen = ConcurrentHashMap.newKeySet<String>().also { it.addAll(Config(ctx).httpsSeen) }
    private val states = ConcurrentHashMap<String, State>()
    /** Bruecke (Host, Port) je Server-ID, solange der Server sie braucht und der Verwalter sie geliefert hat. */
    private val bridges = ConcurrentHashMap<String, Pair<String, Int>>()
    /** Antwort der Bruecke samt Abrufzeit: alle 12 Stunden neu anfragen (haelt den Eintrag dort aktiv, sonst raeumt die Bruecke nach 30 Tagen auf). */
    private val bridgeCache = ConcurrentHashMap<String, Pair<Pair<String, Int>, Long>>()
    private val lock = Object()

    /** Zustand eines Servers; Eintraege mit demselben erkannten Ziel teilen sich eine Welt im Proxy und damit den Zustand. */
    fun state(id: String): State? = states[id] ?: resolved[id]?.let { t ->
        val port = servers.firstOrNull { it.id == id }?.port
        servers.firstOrNull { it.id != id && it.port == port && resolved[it.id] == t && states[it.id] != null }?.let { states[it.id] }
    }

    /** Welcher Weg wurde erkannt (null, solange der Server nicht antwortet). */
    fun target(id: String): Target? = resolved[id]

    /** Geht die Konsole ueber eine Bruecke? */
    fun bridged(id: String): Boolean = bridges.containsKey(id)

    /** Laeuft der Prozess (oder gibt es nichts zu tun)? */
    fun healthy() = running && (json == EMPTY || process?.isAlive == true)

    fun start(servers: List<ServerEntry>) {
        if (running) return
        running = true
        this.servers = servers
        thread(isDaemon = true, name = "nnproxy") { supervise() }
        thread(isDaemon = true, name = "nnprobe") { probeLoop() }
    }

    /** Serverliste geaendert: sofort neu pruefen; der Prozess startet nur neu, wenn sich die Konfiguration aendert. */
    fun update(servers: List<ServerEntry>) {
        this.servers = servers
        synchronized(lock) { lock.notifyAll() }
    }

    fun stop() {
        running = false
        process?.destroyForcibly()
        process = null
        synchronized(lock) { lock.notifyAll() }
    }

    private fun probeLoop() {
        while (running) {
            val list = servers.filter { it.enabled }
            resolved.keys.retainAll(list.map { it.id }.toSet())
            for (s in list) {
                val key = "${s.host.lowercase()}:${s.port}"
                val t = choose(allowed(candidates(s.host), key in httpsSeen)) { probe(it, s.port) }
                if (t?.https == true && httpsSeen.add(key)) Config(ctx).httpsSeen = httpsSeen.toSet()
                if (t != null) resolved[s.id] = t else { resolved.remove(s.id); states[s.id] = State.UNREACHABLE }
                val cfg = Config(ctx)
                val b = if (t != null && needsBridge(t)) bridgeFor(cfg.bridgeUrl, s, t) else null
                if (b != null) bridges[s.id] = b else bridges.remove(s.id)
            }
            bridges.keys.retainAll(list.map { it.id }.toSet())
            val next = configJson(list, resolved, bridges)
            if (next != json) {
                json = next
                process?.destroy() // der Supervisor startet mit der neuen Konfiguration
            }
            synchronized(lock) { if (running) lock.wait(30_000) }
        }
    }

    /** Fragt (und merkt sich) die Bruecke fuer einen Server; ohne Einstellung oder bei Fehler null (dann geht die Konsole direkt). */
    private fun bridgeFor(url: String, s: ServerEntry, t: Target): Pair<String, Int>? {
        if (!validBridgeUrl(url)) return null
        val key = "$url|${t.https}|${s.host.lowercase()}|${s.port}"
        val cached = bridgeCache[key]
        if (cached != null && System.currentTimeMillis() - cached.second < BRIDGE_TTL_MS) return cached.first
        // Bei einem Fehler bleibt der alte Name in Gebrauch, bis die Bruecke wieder antwortet
        return requestBridge(url, bridgeBody(s.host, t, s.port))?.also { bridgeCache[key] = it to System.currentTimeMillis() } ?: cached?.first
    }

    private fun supervise() {
        while (running) {
            val cfgText = json
            if (cfgText == EMPTY) { Thread.sleep(1_000); continue }
            try {
                val file = File(ctx.filesDir, "nnproxy.json").apply { writeText(cfgText) }
                val args = listOf(libFile(ctx).path, "-config", file.path) + if (BuildConfig.DEBUG) listOf("-v") else emptyList()
                val pb = ProcessBuilder(args).redirectErrorStream(true)
                pb.environment()["NNP_DNS"] = dnsServer()
                pb.environment()["NNP_LOCAL_IPS"] = localIps().joinToString(",")
                val p = pb.start()
                process = p
                p.inputStream.bufferedReader().forEachLine { line ->
                    if (BuildConfig.DEBUG) android.util.Log.i("nnproxy", line)
                    parseLine(line)?.let { (id, s) -> states[id] = s }
                }
                p.waitFor()
            } catch (_: Exception) {
            }
            states.keys.retainAll { resolved.containsKey(it) }
            if (running) Thread.sleep(5_000)
        }
    }

    /** DNS-Server des aktiven Netzes (Android hat keine resolv.conf fuer Go), sonst 1.1.1.1. */
    private fun dnsServer(): String = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm.getLinkProperties(cm.activeNetwork)?.dnsServers?.filterIsInstance<Inet4Address>()?.firstOrNull()?.hostAddress ?: "1.1.1.1"
    } catch (_: Exception) { "1.1.1.1" }

    companion object {
        private const val EMPTY = """{"worlds":[]}"""
        private val ipv4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

        fun isIpv4(host: String) = ipv4.matches(host)

        /** Private IPv4-Adressen der WLAN-/Hotspot-Schnittstellen. Android verbietet Apps das Auflisten per Netlink, daher reichen wir sie dem Proxy weiter. */
        fun localIps(): List<String> = try {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && listOf("wlan", "ap", "swlan", "eth").any { p -> it.name.startsWith(p) } }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }.mapNotNull { it.hostAddress }
        } catch (_: Exception) { emptyList() }

        fun libFile(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, "libnnproxy.so")

        /** Nur auf Geraeten mit dem passenden Binary (arm64). */
        fun available(ctx: Context) = libFile(ctx).canExecute()

        /**
         * Wege zum Server, in dieser Reihenfolge probiert. Bei einem Hostnamen: HTTPS (aktuelle Konsolen verlangen es), dann HTTP.
         * Bei einer reinen IP nur HTTP: Die Konsole verbindet sich nur mit einem Namen, dessen Zertifikat passt, HTTPS per IP geht also
         * nicht (Fehler 115). Ein Server mit HTTP wird ueber die Bruecke erreicht (siehe [needsBridge]); antwortet er nur per HTTPS,
         * braucht er den Hostnamen (Hinweis auf der Karte).
         */
        fun candidates(host: String): List<Target> =
            if (ipv4.matches(host)) listOf(Target(host, false)) else listOf(Target(host, true), Target(host, false))

        /** Hat der Server schon einmal HTTPS gesprochen, bleibt nur HTTPS erlaubt (kein stiller Rueckfall auf HTTP). */
        fun allowed(list: List<Target>, httpsSeen: Boolean) = if (httpsSeen) list.filter { it.https } else list

        /** Der erste Weg, der antwortet. */
        fun choose(list: List<Target>, answers: (Target) -> Boolean): Target? = list.firstOrNull { answers(it) }

        /** Fragt GET /v1/join ab (so prueft auch der Proxy). Ein gueltiges Zertifikat ist Voraussetzung fuer HTTPS. */
        private fun probe(t: Target, port: Int): Boolean = try {
            val c = URL("${if (t.https) "https" else "http"}://${t.host}:$port/v1/join").openConnection() as HttpURLConnection
            c.connectTimeout = 4_000; c.readTimeout = 4_000; c.instanceFollowRedirects = false
            try { c.responseCode == 200 && c.inputStream.bufferedReader().readText().contains("\"protocol\"") } finally { c.disconnect() }
        } catch (_: Exception) { false }

        /** Anfragen gehen nur an eine vollstaendige https-Adresse mit Hostnamen (kein Klartext, keine halb getippte Adresse). */
        fun validBridgeUrl(url: String): Boolean = try {
            val u = java.net.URI(url.trim())
            u.scheme == "https" && !u.host.isNullOrEmpty() && '.' in u.host && u.userInfo == null && (u.path.isNullOrEmpty() || u.path == "/")
        } catch (_: Exception) { false }

        /** Konsolen verlangen HTTPS mit gueltigem Zertifikat fuer den Hostnamen: bei HTTP oder einer reinen IP braucht es eine Bruecke. */
        fun needsBridge(t: Target) = !t.https || isIpv4(t.host)

        /** Anfrage an den Bruecken-Verwalter (siehe docs/BRUECKE-PLAN.md im Server-Repo): Ziel, Schema und Signaling-Port. */
        fun bridgeBody(host: String, t: Target, port: Int): String {
            val o = JSONObject().put("scheme", if (t.https) "https" else "http").put("port", port).put("signalingPort", port)
            if (isIpv4(host)) o.put("ip", host) else o.put("host", host.lowercase())
            return o.toString()
        }

        /** Antwort des Verwalters: {"host": "...", "port": 20101} oder null bei etwas anderem. */
        fun parseBridge(text: String): Pair<String, Int>? = try {
            val o = JSONObject(text)
            val h = o.getString("host"); val p = o.getInt("port")
            if (h.isNotBlank() && p in 1..65535) h to p else null
        } catch (_: Exception) { null }

        /** Adresse der voreingestellten Bruecke (leer lassen in den Einstellungen schaltet sie aus). */
        const val DEFAULT_BRIDGE_URL = "https://bridge.sylvel.com"
        private const val BRIDGE_TTL_MS = 12 * 60 * 60 * 1000L

        private fun requestBridge(url: String, body: String): Pair<String, Int>? = try {
            val c = URL(url.trimEnd('/') + "/bridge").openConnection() as HttpURLConnection
            c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 6_000; c.readTimeout = 8_000; c.instanceFollowRedirects = false
            c.setRequestProperty("Content-Type", "application/json")
            try {
                c.outputStream.use { it.write(body.toByteArray()) }
                if (c.responseCode == 200) parseBridge(c.inputStream.bufferedReader().readText()) else null
            } finally { c.disconnect() }
        } catch (_: Exception) { null }

        /**
         * Konfiguration fuer den Proxy: ein "world" pro erreichbarem Server, Name = Server-ID (fuer die Zuordnung der Logzeilen).
         * Mit Bruecke kommt die Server-Info weiter vom echten Server, die Konsole geht aber zur Bruecke (transfer_host/transfer_port).
         */
        fun configJson(servers: List<ServerEntry>, resolved: Map<String, Target>, bridges: Map<String, Pair<String, Int>> = emptyMap()): String {
            val worlds = JSONArray()
            servers.filter { it.enabled }
                .mapNotNull { s -> resolved[s.id]?.let { s to it } }
                .distinctBy { (s, t) -> t.host.lowercase() to s.port }
                .forEach { (s, t) ->
                    val w = JSONObject().put("name", s.id).put("host", t.host).put("port", s.port).put("https", t.https)
                    if (s.name.isNotBlank()) w.put("display_name", s.name) // die LAN-Liste zeigt den eigenen Namen, nicht den wechselnden des Servers
                    bridges[s.id]?.let { (h, p) -> w.put("transfer_host", h).put("transfer_port", p) }
                    worlds.put(w)
                }
            return if (worlds.length() == 0) EMPTY else JSONObject().put("worlds", worlds).toString()
        }

        private val world = Regex("""\bworld=(\S+)""")

        /** Wertet eine Logzeile des Proxys aus: (Server-ID, Zustand) oder null. */
        fun parseLine(line: String): Pair<String, State>? {
            val id = world.find(line)?.groupValues?.get(1)?.trim('"') ?: return null
            val state = when {
                "msg=\"console joined" in line -> State.JOINED
                "msg=\"console transferred\"" in line || "msg=\"world announced\"" in line -> State.ANNOUNCED
                "msg=\"server info unavailable\"" in line -> State.UNREACHABLE
                else -> return null
            }
            return id to state
        }
    }
}
