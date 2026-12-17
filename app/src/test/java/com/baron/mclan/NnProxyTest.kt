package com.baron.mclan

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NnProxyTest {
    private fun s(id: String, host: String, port: Int = 19132, enabled: Boolean = true, https: Boolean = false) =
        ServerEntry(id, id, host, port, enabled, https)

    @Test fun configHasOneWorldPerActiveServerNamedByIdWithHttpsFlag() {
        val w = JSONObject(NnProxy.configJson(listOf(s("a", "mc.example.com", https = true), s("b", "10.0.0.5", 19134), s("off", "x", enabled = false))))
            .getJSONArray("worlds")
        assertEquals(2, w.length())
        assertEquals("a", w.getJSONObject(0).getString("name"))
        assertEquals(true, w.getJSONObject(0).getBoolean("https"))
        assertEquals(19134, w.getJSONObject(1).getInt("port"))
    }

    @Test fun duplicateAddressesAreDroppedBecauseTheProxyRejectsThem() {
        val w = JSONObject(NnProxy.configJson(listOf(s("a", "Mc.Example.com"), s("b", "mc.example.com")))).getJSONArray("worlds")
        assertEquals(1, w.length())
    }

    @Test fun noActiveServerGivesAnEmptyConfig() {
        assertEquals(0, JSONObject(NnProxy.configJson(listOf(s("a", "h", enabled = false)))).getJSONArray("worlds").length())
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

    @Test fun anIpWithHttpsBecomesTheSslipNameForTheCertificate() {
        assertEquals("203-0-113-7.sslip.io", NnProxy.tlsHost("203.0.113.7", true))
        assertEquals("203.0.113.7", NnProxy.tlsHost("203.0.113.7", false))
        assertEquals("mc.example.com", NnProxy.tlsHost("mc.example.com", true))
        val w = JSONObject(NnProxy.configJson(listOf(s("a", "203.0.113.7", https = true)))).getJSONArray("worlds")
        assertEquals("203-0-113-7.sslip.io", w.getJSONObject(0).getString("host"))
    }
}
