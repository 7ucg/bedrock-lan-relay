package com.baron.mclan

import android.content.Context
import android.net.ConnectivityManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Konsolen-Modus: startet das mitgelieferte NetherNetProxy (libnnproxy.so, siehe native/). Aktuelle Konsolen suchen LAN-Spiele
 * nur noch per NetherNet (UDP 7551). Der Proxy zeigt die Server dort an, nimmt die Konsole kurz entgegen und schickt sie per
 * Transfer-Paket direkt zum Server, wo sie sich mit der eigenen Identitaet anmeldet. Der Spielverkehr laeuft nicht ueber das Handy.
 */
class NnProxy(private val ctx: Context) {
    enum class State { ANNOUNCED, UNREACHABLE, JOINED }

    @Volatile private var running = false
    @Volatile private var process: Process? = null
    @Volatile private var json = EMPTY
    private val states = ConcurrentHashMap<String, State>()

    fun state(id: String): State? = states[id]

    /** Laeuft der Prozess (oder gibt es nichts zu tun)? */
    fun healthy() = running && (json == EMPTY || process?.isAlive == true)

    fun start(servers: List<ServerEntry>) {
        if (running) return
        running = true
        json = configJson(servers)
        thread(isDaemon = true, name = "nnproxy") { supervise() }
    }

    /** Serverliste geaendert: der Prozess wird nur neu gestartet, wenn sich die Konfiguration aendert. */
    fun update(servers: List<ServerEntry>) {
        val next = configJson(servers)
        if (next == json) return
        json = next
        states.clear()
        process?.destroy()
    }

    fun stop() {
        running = false
        process?.destroyForcibly()
        process = null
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
            states.clear()
            if (running) Thread.sleep(5_000)
        }
    }

    /** DNS-Server des aktiven Netzes (Android hat keine resolv.conf fuer Go), sonst 1.1.1.1. */
    private fun dnsServer(): String = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm.getLinkProperties(cm.activeNetwork)?.dnsServers?.filterIsInstance<Inet4Address>()?.firstOrNull()?.hostAddress ?: "1.1.1.1"
    } catch (_: Exception) { "1.1.1.1" }

    companion object {
        /** Private IPv4-Adressen der WLAN-/Hotspot-Schnittstellen. Android verbietet Apps das Auflisten per Netlink, daher reichen wir sie dem Proxy weiter. */
        fun localIps(): List<String> = try {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && listOf("wlan", "ap", "swlan", "eth").any { p -> it.name.startsWith(p) } }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }.mapNotNull { it.hostAddress }
        } catch (_: Exception) { emptyList() }

        private const val EMPTY = """{"worlds":[]}"""

        fun libFile(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, "libnnproxy.so")

        /** Nur auf Geraeten mit dem passenden Binary (arm64). */
        fun available(ctx: Context) = libFile(ctx).canExecute()

        private val ipv4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

        /**
         * Mit HTTPS braucht der Server ein Zertifikat fuer einen Namen. Eine reine IPv4-Adresse wird deshalb zu
         * "a-b-c-d.sslip.io" (zeigt auf genau diese IP), so muss man nur die IP eintippen.
         */
        fun tlsHost(host: String, https: Boolean) =
            if (https && ipv4.matches(host)) host.replace('.', '-') + ".sslip.io" else host

        /** Konfiguration fuer den Proxy: ein "world" pro aktivem Server, Name = Server-ID (fuer die Zuordnung der Logzeilen). */
        fun configJson(servers: List<ServerEntry>): String {
            val worlds = JSONArray()
            servers.filter { it.enabled }.distinctBy { tlsHost(it.host, it.https).lowercase() to it.port }.forEach {
                worlds.put(
                    JSONObject().put("name", it.id).put("host", tlsHost(it.host, it.https)).put("port", it.port).put("https", it.https),
                )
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
