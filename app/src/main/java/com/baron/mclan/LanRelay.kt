package com.baron.mclan

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Macht beliebig viele Bedrock-Server im lokalen Netz als LAN-Spiel sichtbar.
 *
 * Die Konsole schickt ihren Ping per Broadcast an [discoveryPort]. Fuer jeden erreichbaren Server antwortet das Relay
 * mit einem eigenen Pong, der von einem eigenen UDP-Port kommt (Name, GUID und Port umgeschrieben). Die Konsole
 * verbindet sich mit dem Absender des Pongs; ab dort leitet die Route des Servers alle Pakete weiter.
 */
class LanRelay(
    private val discoveryPort: Int = 19132,
    private val pollMs: Long = 4_000,
    private val idleMs: Long = 60_000,
) {
    data class RouteStatus(
        val id: String, val online: Boolean, val rttMs: Int, val players: Int, val maxPlayers: Int,
        val port: Int, val clients: Int, val packets: Long,
    )

    private class Session(val socket: DatagramSocket, @Volatile var last: Long)

    @Volatile var running = false
        private set
    private val routes = ConcurrentHashMap<String, Route>()
    @Volatile private var discovery: DatagramSocket? = null
    private val lastPing = ConcurrentHashMap<InetAddress, Long>()
    private val probeTimeout = minOf(2_000L, pollMs).toInt()

    private fun allowed(a: InetAddress) = a.isSiteLocalAddress || a.isLinkLocalAddress || a.isLoopbackAddress

    private inner class Route(@Volatile var entry: ServerEntry) {
        @Volatile var alive = true
        @Volatile var front: DatagramSocket = DatagramSocket(0)
        @Volatile var remote: InetSocketAddress? = null
        @Volatile var pong: RakNet.Pong? = null
        @Volatile var rtt = 0
        @Volatile var lastOk = 0L
        @Volatile var packets = 0L
        val sessions = ConcurrentHashMap<SocketAddress, Session>()
        val guid = (entry.host + ":" + entry.port).hashCode().toLong() * 0x9E3779B1L + entry.id.hashCode()

        val online get() = pong != null && System.currentTimeMillis() - lastOk < pollMs * 2 + probeTimeout

        init {
            supervise("front-${entry.name}") { serveFront() }
            supervise("poll-${entry.name}") { poll() }
        }

        private fun supervise(name: String, body: () -> Unit) = thread(isDaemon = true, name = name) {
            while (alive && running) {
                try { body() } catch (_: Exception) {}
                if (alive && running) Thread.sleep(1_000)
            }
        }

        private fun poll() {
            DatagramSocket().use { s ->
                s.soTimeout = probeTimeout
                val buf = ByteArray(2048)
                while (alive && running) {
                    try {
                        val to = InetSocketAddress(InetAddress.getByName(entry.host), entry.port).also { remote = it }
                        val t0 = System.currentTimeMillis()
                        val ping = RakNet.ping(t0)
                        s.send(DatagramPacket(ping, ping.size, to))
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        RakNet.parsePong(p.data, p.length)?.let {
                            pong = it; lastOk = System.currentTimeMillis(); rtt = (lastOk - t0).toInt()
                        }
                    } catch (_: java.io.IOException) {
                        // Timeout, DNS- oder Netzfehler: der Server gilt nach dem Zeitfenster als offline
                    }
                    Thread.sleep(pollMs)
                }
            }
        }

        fun announce(to: SocketAddress, time: Long) {
            val p = pong ?: return
            if (!online || !entry.enabled) return
            val b = RakNet.buildPong(time, guid, RakNet.rewrite(p.motd, entry.name, guid, front.localPort))
            try { front.send(DatagramPacket(b, b.size, to)) } catch (_: Exception) {}
        }

        private fun serveFront() {
            val s = DatagramSocket(0).also { front.close(); front = it }
            val buf = ByteArray(65535)
            while (alive && running) {
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                if (!allowed(p.address)) continue
                packets++
                if (RakNet.isPing(p.data, p.length)) { announce(p.socketAddress, RakNet.pingTime(p.data)); continue }
                val to = remote ?: continue
                val sess = sessions[p.socketAddress]
                    ?: if (sessions.size >= MAX_SESSIONS) continue else sessions.computeIfAbsent(p.socketAddress) { open(it) }
                sess.last = System.currentTimeMillis()
                try { sess.socket.send(DatagramPacket(p.data, p.offset, p.length, to)) } catch (_: Exception) {}
            }
        }

        private fun open(client: SocketAddress): Session {
            val sess = Session(DatagramSocket(), System.currentTimeMillis())
            thread(isDaemon = true, name = "session-${entry.name}") {
                val buf = ByteArray(65535)
                while (alive && running) {
                    val p = DatagramPacket(buf, buf.size)
                    try { sess.socket.receive(p) } catch (_: Exception) { break }
                    sess.last = System.currentTimeMillis(); packets++
                    try { front.send(DatagramPacket(p.data, p.offset, p.length, client)) } catch (_: Exception) {}
                }
            }
            return sess
        }

        fun expire(now: Long) {
            sessions.entries.removeIf { (_, s) -> (now - s.last > idleMs).also { if (it) s.socket.close() } }
        }

        fun close() {
            alive = false
            front.close()
            sessions.values.forEach { it.socket.close() }
            sessions.clear()
        }

        fun status() = RouteStatus(
            entry.id, online, rtt, pong?.players ?: 0, pong?.maxPlayers ?: 0, front.localPort, sessions.size, packets,
        )
    }

    fun start(servers: List<ServerEntry>) {
        running = true
        update(servers)
        thread(isDaemon = true, name = "discovery") {
            while (running) {
                try { serveDiscovery() } catch (_: Exception) {}
                if (running) Thread.sleep(1_000)
            }
        }
        thread(isDaemon = true, name = "gc") {
            while (running) {
                Thread.sleep(5_000)
                val now = System.currentTimeMillis()
                routes.values.forEach { it.expire(now) }
                if (lastPing.size > 256) lastPing.clear()
            }
        }
    }

    private fun serveDiscovery() {
        val s = DatagramSocket(null).apply {
            reuseAddress = true
            broadcast = true
            bind(InetSocketAddress(this@LanRelay.discoveryPort)) // nicht DatagramSocket.localPort (= 0 vor dem Binden)
        }
        discovery = s
        val buf = ByteArray(2048)
        while (running) {
            val p = DatagramPacket(buf, buf.size)
            s.receive(p)
            if (!allowed(p.address) || !RakNet.isPing(p.data, p.length)) continue
            val now = System.currentTimeMillis()
            if (now - (lastPing.put(p.address, now) ?: 0) < 150) continue // Flut pro Absender bremsen
            val time = RakNet.pingTime(p.data)
            routes.values.forEach { it.announce(p.socketAddress, time) }
        }
    }

    /** Gleicht die laufenden Routen mit der Liste ab; unveraenderte Verbindungen bleiben bestehen. */
    fun update(servers: List<ServerEntry>) {
        val wanted = servers.filter { it.enabled }.associateBy { it.id }
        routes.keys.filter { id -> wanted[id]?.let { it.host == routes[id]!!.entry.host && it.port == routes[id]!!.entry.port } != true }
            .forEach { routes.remove(it)?.close() }
        wanted.forEach { (id, e) ->
            val r = routes[id]
            if (r == null) routes[id] = Route(e) else r.entry = e
        }
    }

    fun status(): List<RouteStatus> = routes.values.map { it.status() }

    fun healthy() = running && discovery?.isClosed == false && routes.values.all { !it.front.isClosed }

    fun stop() {
        running = false
        discovery?.close()
        routes.values.forEach { it.close() }
        routes.clear()
    }

    companion object {
        const val MAX_SESSIONS = 16
    }
}
