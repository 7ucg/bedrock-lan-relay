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
 */
class NnProxy(private val ctx: Context) {
    enum class State { ANNOUNCED, UNREACHABLE, JOINED }

    /** Ein erreichbarer Weg zum Server: Host (bei IPs ggf. der sslip.io-Name) und ob per HTTPS. */
    data class Target(val host: String, val https: Boolean)

    @Volatile private var running = false
    @Volatile private var process: Process? = null
    @Volatile private var servers: List<ServerEntry> = emptyList()
    @Volatile private var json = EMPTY
    private val resolved = ConcurrentHashMap<String, Target>()
    /** Server (Host:Port), die schon einmal per HTTPS geantwortet haben: von da an kein Rueckfall auf HTTP mehr (Schutz vor Downgrade). */
    private val httpsSeen = ConcurrentHashMap.newKeySet<String>()
    private val states = ConcurrentHashMap<String, State>()
    private val lock = Object()

    /** Zustand eines Servers; Eintraege mit demselben erkannten Ziel teilen sich eine Welt im Proxy und damit den Zustand. */
    fun state(id: String): State? = states[id] ?: resolved[id]?.let { t ->
        val port = servers.firstOrNull { it.id == id }?.port
        servers.firstOrNull { it.id != id && it.port == port && resolved[it.id] == t && states[it.id] != null }?.let { states[it.id] }
    }

    /** Welcher Weg wurde erkannt (null, solange der Server nicht antwortet). */
    fun target(id: String): Target? = resolved[id]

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
                if (t?.https == true) httpsSeen.add(key)
                if (t != null) resolved[s.id] = t else { resolved.remove(s.id); states[s.id] = State.UNREACHABLE }
            }
            val next = configJson(list, resolved)
            if (next != json) {
                json = next
                process?.destroy() // der Supervisor startet mit der neuen Konfiguration
            }
            synchronized(lock) { if (running) lock.wait(30_000) }
        }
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
         * Reihenfolge, in der Wege zum Server probiert werden. HTTPS zuerst (aktuelle Konsolen verlangen es). Eine reine IPv4-Adresse
         * hat kein Zertifikat, deshalb wird zuerst "a-b-c-d.sslip.io" (zeigt auf genau diese IP) versucht, dann HTTP ueber die IP.
         */
        fun candidates(host: String): List<Target> =
            if (ipv4.matches(host)) listOf(Target(host.replace('.', '-') + ".sslip.io", true), Target(host, false))
            else listOf(Target(host, true), Target(host, false))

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

        /** Konfiguration fuer den Proxy: ein "world" pro erreichbarem Server, Name = Server-ID (fuer die Zuordnung der Logzeilen). */
        fun configJson(servers: List<ServerEntry>, resolved: Map<String, Target>): String {
            val worlds = JSONArray()
            servers.filter { it.enabled }
                .mapNotNull { s -> resolved[s.id]?.let { s to it } }
                .distinctBy { (s, t) -> t.host.lowercase() to s.port }
                .forEach { (s, t) ->
                    worlds.put(JSONObject().put("name", s.id).put("host", t.host).put("port", s.port).put("https", t.https))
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
