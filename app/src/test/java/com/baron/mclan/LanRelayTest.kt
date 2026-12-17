package com.baron.mclan

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanRelayTest {
    private val lo = InetAddress.getLoopbackAddress()

    /** Falscher Bedrock-Server: Ping -> Pong mit Namen, alles andere -> "echo:" + Daten. */
    private fun fakeServer(name: String): DatagramSocket {
        val s = DatagramSocket(0, lo)
        thread(isDaemon = true) {
            val b = ByteArray(1500)
            while (true) {
                val p = DatagramPacket(b, b.size)
                try { s.receive(p) } catch (_: Exception) { return@thread }
                val r = if (RakNet.isPing(p.data, p.length)) {
                    RakNet.buildPong(RakNet.pingTime(p.data), 1, "MCPE;$name;2259;26.71;3;20;1;x;Survival;1;19132;19132;")
                } else "echo:".toByteArray() + p.data.copyOf(p.length)
                s.send(DatagramPacket(r, r.size, p.socketAddress))
            }
        }
        return s
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        repeat(60) { if (cond()) return; Thread.sleep(100) }
        throw AssertionError("Zeitueberschreitung: $what")
    }

    private fun entry(id: String, s: DatagramSocket, name: String) = ServerEntry(id, name, "127.0.0.1", s.localPort)

    @Test
    fun zeigtMehrereServerMitEigenemPortUndGuid() {
        val a = fakeServer("A"); val b = fakeServer("B")
        val relay = LanRelay(discoveryPort = 19201, pollMs = 200)
        relay.start(listOf(entry("a", a, "Anna"), entry("b", b, "Ben")))
        try {
            waitFor("beide online") { relay.status().count { it.online } == 2 }
            val c = DatagramSocket().apply { soTimeout = 500 }
            val ping = RakNet.ping(42)
            c.send(DatagramPacket(ping, ping.size, lo, 19201))
            val pongs = mutableListOf<Pair<Int, RakNet.Pong>>()
            repeat(2) {
                val p = DatagramPacket(ByteArray(2000), 2000)
                c.receive(p)
                pongs += p.port to RakNet.parsePong(p.data, p.length)!!
            }
            assertEquals(setOf("Anna", "Ben"), pongs.map { it.second.motd.split(";")[1] }.toSet())
            assertEquals(2, pongs.map { it.first }.toSet().size)               // zwei Absenderports
            assertEquals(2, pongs.map { it.second.guid }.toSet().size)         // zwei GUIDs
            assertTrue(pongs.all { it.second.motd.split(";")[10] == it.first.toString() })
            assertTrue(pongs.all { it.second.time == 42L && it.second.players == 3 })

            // Verbindung ueber den Port eines Pongs landet beim richtigen Server
            val first = pongs.first { it.second.motd.contains("Anna") }
            val d = "hallo".toByteArray()
            c.send(DatagramPacket(d, d.size, lo, first.first))
            val r = DatagramPacket(ByteArray(100), 100)
            c.receive(r)
            assertEquals("echo:hallo", String(r.data, 0, r.length))
            assertEquals(1, relay.status().first { it.id == "a" }.clients)
        } finally {
            relay.stop()
        }
    }

    @Test
    fun serverOhneAntwortWirdNichtAngekuendigt() {
        val a = fakeServer("A"); val dead = DatagramSocket(0, lo)
        val relay = LanRelay(discoveryPort = 19202, pollMs = 200)
        relay.start(listOf(entry("a", a, "Anna"), entry("t", dead, "Tot")))
        try {
            waitFor("A online") { relay.status().any { it.id == "a" && it.online } }
            val c = DatagramSocket().apply { soTimeout = 800 }
            val ping = RakNet.ping(1)
            c.send(DatagramPacket(ping, ping.size, lo, 19202))
            val p = DatagramPacket(ByteArray(2000), 2000)
            c.receive(p)
            assertTrue(RakNet.parsePong(p.data, p.length)!!.motd.contains("Anna"))
            assertTrue(runCatching { c.receive(DatagramPacket(ByteArray(2000), 2000)) }.isFailure) // kein zweiter Pong
            assertTrue(relay.status().none { it.id == "t" && it.online })
        } finally {
            relay.stop()
        }
    }

    @Test
    fun updateBehaeltBestehendeRoutenUndEntferntAndere() {
        val a = fakeServer("A"); val b = fakeServer("B")
        val relay = LanRelay(discoveryPort = 19203, pollMs = 200)
        val ea = entry("a", a, "Anna")
        relay.start(listOf(ea, entry("b", b, "Ben")))
        try {
            waitFor("online") { relay.status().count { it.online } == 2 }
            val portA = relay.status().first { it.id == "a" }.port
            relay.update(listOf(ea.copy(name = "Anna2"), entry("b", b, "Ben").copy(enabled = false)))
            assertEquals(listOf("a"), relay.status().map { it.id })
            assertEquals(portA, relay.status().first().port) // Route A blieb bestehen
            assertNotEquals(0, portA)
        } finally {
            relay.stop()
        }
    }
}
