package com.baron.mclan

import java.nio.ByteBuffer

/** Der kleine Teil von RakNet, den die LAN-Suche braucht: Unconnected Ping und Pong. */
object RakNet {
    private val MAGIC = intArrayOf(0x00, 0xFF, 0xFF, 0x00, 0xFE, 0xFE, 0xFE, 0xFE, 0xFD, 0xFD, 0xFD, 0xFD, 0x12, 0x34, 0x56, 0x78)
        .map { it.toByte() }.toByteArray()
    private const val PING = 0x01
    private const val PING_OPEN = 0x02
    private const val PONG = 0x1C

    class Pong(val time: Long, val guid: Long, val motd: String) {
        private val parts get() = motd.split(";")
        val players get() = parts.getOrNull(4)?.toIntOrNull() ?: 0
        val maxPlayers get() = parts.getOrNull(5)?.toIntOrNull() ?: 0
    }

    private fun hasMagic(b: ByteArray, at: Int) = (0 until 16).all { b[at + it] == MAGIC[it] }

    fun isPing(b: ByteArray, len: Int) =
        len >= 33 && (b[0].toInt() == PING || b[0].toInt() == PING_OPEN) && hasMagic(b, 9)

    fun pingTime(b: ByteArray): Long = ByteBuffer.wrap(b, 1, 8).long

    fun ping(time: Long, guid: Long = 0): ByteArray =
        ByteBuffer.allocate(33).put(PING.toByte()).putLong(time).put(MAGIC).putLong(guid).array()

    fun parsePong(b: ByteArray, len: Int): Pong? {
        if (len < 35 || b[0].toInt() != PONG || !hasMagic(b, 17)) return null
        val n = ByteBuffer.wrap(b, 33, 2).short.toInt() and 0xFFFF
        if (35 + n > len) return null
        val buf = ByteBuffer.wrap(b)
        return Pong(buf.getLong(1), buf.getLong(9), String(b, 35, n, Charsets.UTF_8))
    }

    fun buildPong(time: Long, guid: Long, motd: String): ByteArray {
        val s = motd.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(35 + s.size).put(PONG.toByte()).putLong(time).putLong(guid).put(MAGIC)
            .putShort(s.size.toShort()).put(s).array()
    }

    /** "MCPE;Name;Protokoll;Version;Spieler;Max;GUID;Untertitel;Modus;1;Port4;Port6;" mit eigenem Namen, GUID und Port. */
    fun rewrite(motd: String, name: String, guid: Long, port: Int): String {
        val f = motd.split(";").toMutableList()
        if (f.size > 1) f[1] = name
        if (f.size > 6) f[6] = guid.toString()
        if (f.size > 10) f[10] = port.toString()
        if (f.size > 11) f[11] = port.toString()
        return f.joinToString(";")
    }
}
