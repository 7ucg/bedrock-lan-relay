package com.baron.mclan

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NnProxyTest {
    private fun s(id: String, host: String, port: Int = 19132, enabled: Boolean = true) = ServerEntry(id, id, host, port, enabled)
    private fun t(host: String, https: Boolean) = NnProxy.Target(host, https)

    @Test fun aBareIpTriesTheSslipNameWithHttpsFirstThenPlainHttp() {
        assertEquals(listOf(t("203-0-113-7.sslip.io", true), t("203.0.113.7", false)), NnProxy.candidates("203.0.113.7"))
    }

    @Test fun aHostNameTriesHttpsFirstThenHttp() {
        assertEquals(listOf(t("mc.example.com", true), t("mc.example.com", false)), NnProxy.candidates("mc.example.com"))
    }

    @Test fun onceHttpsWasSeenThereIsNoFallbackToHttp() {
        val c = NnProxy.candidates("mc.example.com")
        assertEquals(c, NnProxy.allowed(c, false))
        assertEquals(listOf(t("mc.example.com", true)), NnProxy.allowed(c, true))
        assertNull(NnProxy.choose(NnProxy.allowed(c, true)) { !it.https })
    }

    @Test fun theFirstAnsweringWayWinsAndNoAnswerGivesNull() {
        val c = NnProxy.candidates("mc.example.com")
        assertEquals(t("mc.example.com", true), NnProxy.choose(c) { true })
        assertEquals(t("mc.example.com", false), NnProxy.choose(c) { !it.https })
        assertNull(NnProxy.choose(c) { false })
    }

    @Test fun configHasOneWorldPerAnsweringActiveServerWithTheResolvedWay() {
        val list = listOf(s("a", "203.0.113.7"), s("b", "mc.example.com", 19134), s("off", "x", enabled = false), s("dead", "y"))
        val resolved = mapOf("a" to t("203-0-113-7.sslip.io", true), "b" to t("mc.example.com", false), "off" to t("x", true))
        val w = JSONObject(NnProxy.configJson(list, resolved)).getJSONArray("worlds")
        assertEquals(2, w.length())
        assertEquals("a", w.getJSONObject(0).getString("name"))
        assertEquals("203-0-113-7.sslip.io", w.getJSONObject(0).getString("host"))
        assertEquals(true, w.getJSONObject(0).getBoolean("https"))
        assertEquals(false, w.getJSONObject(1).getBoolean("https"))
        assertEquals(19134, w.getJSONObject(1).getInt("port"))
    }

    @Test fun duplicateResolvedAddressesAreDroppedBecauseTheProxyRejectsThem() {
        val resolved = mapOf("a" to t("Mc.Example.com", true), "b" to t("mc.example.com", true))
        val w = JSONObject(NnProxy.configJson(listOf(s("a", "x"), s("b", "y")), resolved)).getJSONArray("worlds")
        assertEquals(1, w.length())
    }

    @Test fun noAnsweringServerGivesAnEmptyConfig() {
        assertEquals(0, JSONObject(NnProxy.configJson(listOf(s("a", "h")), emptyMap())).getJSONArray("worlds").length())
    }

    @Test fun logLinesMapToStates() {
        val base = "time=2026-12-17T12:00:00.000Z level=INFO"
        assertEquals("a" to NnProxy.State.ANNOUNCED, NnProxy.parseLine("$base msg=\"world announced\" world=a level=\"Java + Bedrock\" version=26.71 id=1"))
        assertEquals("a" to NnProxy.State.JOINED, NnProxy.parseLine("$base msg=\"console joined, transferring\" world=a remote=1.2.3.4:5 target=h:19132"))
        assertEquals("a" to NnProxy.State.ANNOUNCED, NnProxy.parseLine("$base msg=\"console transferred\" world=a target=h:19132"))
        assertEquals("a" to NnProxy.State.UNREACHABLE, NnProxy.parseLine("time=x level=WARN msg=\"server info unavailable\" world=a url=u error=e"))
        assertNull(NnProxy.parseLine("$base msg=\"announcing worlds on LAN\" version=v0.2.1"))
        assertNull(NnProxy.parseLine("$base msg=\"client protocol\" world=a protocol=2259"))
    }
}
