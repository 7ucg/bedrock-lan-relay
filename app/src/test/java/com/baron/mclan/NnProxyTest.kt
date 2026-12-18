package com.baron.mclan

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NnProxyTest {
    private fun s(id: String, host: String, port: Int = 19132, enabled: Boolean = true) = ServerEntry(id, id, host, port, enabled)
    private fun t(host: String, https: Boolean) = NnProxy.Target(host, https)

    @Test fun aBareIpOnlyTriesPlainHttpBecauseConsolesCannotUseHttpsOverAnIp() {
        assertEquals(listOf(t("203.0.113.7", false)), NnProxy.candidates("203.0.113.7"))
    }

    @Test fun onlyAPlainIpv4CountsAsAnIp() {
        assertEquals(true, NnProxy.isIpv4("203.0.113.7"))
        assertEquals(false, NnProxy.isIpv4("play.example.com"))
        assertEquals(false, NnProxy.isIpv4("203.0.113.7.example.com"))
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
        val resolved = mapOf("a" to t("play.example.org", true), "b" to t("mc.example.com", false), "off" to t("x", true))
        val w = JSONObject(NnProxy.configJson(list, resolved)).getJSONArray("worlds")
        assertEquals(2, w.length())
        assertEquals("a", w.getJSONObject(0).getString("name"))
        assertEquals("play.example.org", w.getJSONObject(0).getString("host"))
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

    @Test fun httpOrABareIpNeedsABridgeButAHttpsNameDoesNot() {
        assertEquals(true, NnProxy.needsBridge(t("mc.example.com", false)))
        assertEquals(true, NnProxy.needsBridge(t("203.0.113.7", true)))
        assertEquals(false, NnProxy.needsBridge(t("mc.example.com", true)))
        assertEquals(false, NnProxy.needsBridge(t("play.example.org", true)))
    }

    @Test fun bridgeRequestCarriesTargetSchemeAndSignalingPort() {
        val ip = JSONObject(NnProxy.bridgeBody("203.0.113.7", t("203.0.113.7", false), 19133))
        assertEquals("203.0.113.7", ip.getString("ip")); assertEquals(false, ip.has("host"))
        assertEquals("http", ip.getString("scheme")); assertEquals(19133, ip.getInt("signalingPort"))
        val name = JSONObject(NnProxy.bridgeBody("Mc.Example.com", t("mc.example.com", true), 19132))
        assertEquals("mc.example.com", name.getString("host")); assertEquals("https", name.getString("scheme"))
    }

    @Test fun bridgeAnswerIsParsedAndGarbageIsRejected() {
        assertEquals("b.example" to 20101, NnProxy.parseBridge("""{"host":"b.example","port":20101}"""))
        assertNull(NnProxy.parseBridge("adresse 10.0.0.2 nicht erlaubt"))
        assertNull(NnProxy.parseBridge("""{"host":"","port":20101}"""))
        assertNull(NnProxy.parseBridge("""{"host":"b.example","port":0}"""))
    }

    @Test fun bridgedWorldKeepsTheRealServerAndAddsTheTransferTarget() {
        val list = listOf(s("a", "203.0.113.7"), s("b", "mc.example.com"))
        val resolved = mapOf("a" to t("203.0.113.7", false), "b" to t("mc.example.com", true))
        val w = JSONObject(NnProxy.configJson(list, resolved, mapOf("a" to ("b.example" to 20101)))).getJSONArray("worlds")
        assertEquals("203.0.113.7", w.getJSONObject(0).getString("host"))
        assertEquals("b.example", w.getJSONObject(0).getString("transfer_host"))
        assertEquals(20101, w.getJSONObject(0).getInt("transfer_port"))
        assertEquals(false, w.getJSONObject(1).has("transfer_host"))
    }

    @Test fun requestsGoOnlyToACompleteHttpsAddress() {
        assertEquals(true, NnProxy.validBridgeUrl("https://bridge.example:20400"))
        assertEquals(true, NnProxy.validBridgeUrl("https://bridge.example/"))
        for (bad in listOf("", "https://", "https://15", "https://localhost", "http://bridge.example", "https://u:p@bridge.example", "https://bridge.example/x", "bridge.example", "https://bridge .example")) {
            assertEquals(bad, false, NnProxy.validBridgeUrl(bad))
        }
    }

    @Test fun theLanListShowsTheNameChosenInTheApp() {
        val list = listOf(ServerEntry("a", "Mein Lifeboat", "203.0.113.7", 19132, true), ServerEntry("b", "", "mc.example.com", 19132, true))
        val resolved = mapOf("a" to t("203.0.113.7", false), "b" to t("mc.example.com", true))
        val w = JSONObject(NnProxy.configJson(list, resolved)).getJSONArray("worlds")
        assertEquals("Mein Lifeboat", w.getJSONObject(0).getString("display_name"))
        assertEquals(false, w.getJSONObject(1).has("display_name"))
    }
}
