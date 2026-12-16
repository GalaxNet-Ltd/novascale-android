package cc.galaxnet.novascale.tailnet

import cc.galaxnet.novascale.core.TailnetConnectionPath
import cc.galaxnet.novascale.core.TailnetPingFailure
import cc.galaxnet.novascale.core.TailnetWireGuardHandshake
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoTailnetStateTest {
    @Test
    fun persistedIdentityDoesNotBypassBrowserLogin() {
        assertFalse(backendCanBeReportedConnected("NeedsLogin", hasIdentity = true))
        assertFalse(backendCanBeReportedConnected("Starting", hasIdentity = true))
    }

    @Test
    fun runningBackendStillRequiresAnIdentity() {
        assertFalse(backendCanBeReportedConnected("Running", hasIdentity = false))
        assertTrue(backendCanBeReportedConnected("Running", hasIdentity = true))
    }

    @Test
    fun sessionHandshakeAndDiscoveryPathAreIndependent() {
        val hybrid = parsePingResult(
            """{"ip":"fd7a:115c:a1e0::2","latencyMillis":8.25,"path":"derp","relayRegion":"FRA","wireGuardHandshake":"hybrid"}""",
            "fd7a:115c:a1e0::2",
        )
        assertEquals(TailnetWireGuardHandshake.HYBRID_POST_QUANTUM, hybrid.wireGuardHandshake)
        assertEquals(TailnetConnectionPath.DERP_RELAY, hybrid.path)
        assertEquals("FRA", hybrid.relayRegion)
        assertEquals(8.25, hybrid.latencyMilliseconds)
        val classic = parsePingResult(
            """{"latencyMillis":1,"path":"direct","wireGuardHandshake":"classic"}""",
            "100.64.0.2",
        )
        assertEquals(TailnetWireGuardHandshake.CLASSIC, classic.wireGuardHandshake)
        assertEquals(TailnetConnectionPath.DIRECT, classic.path)
    }

    @Test
    fun missingOrUnrecognizedHandshakeDoesNotImplyClassicOrBreakLatency() {
        for (field in listOf("", ""","wireGuardHandshake":null""", ""","wireGuardHandshake":"other"""")) {
            val sample = parsePingResult("""{"latencyMillis":2.5$field}""", "100.64.0.2")
            assertNull(sample.wireGuardHandshake)
            assertEquals(2.5, sample.latencyMilliseconds)
        }
    }

    @Test
    fun failureDoesNotReuseEarlierHandshakeEvenWhenRouteIsRetained() {
        val hybrid = parsePingResult(
            """{"latencyMillis":3,"path":"peer-relay","wireGuardHandshake":"hybrid"}""", "100.64.0.2",
        )
        val failed = parsePingResult("""{"failure":"timeout","wireGuardHandshake":"hybrid"}""", "100.64.0.2")
        val state = TailnetPingUiState(samples = listOf(TailnetPingSample(1, hybrid), TailnetPingSample(2, failed)))
        assertEquals(TailnetConnectionPath.PEER_RELAY, state.latestPathResult?.path)
        assertEquals(TailnetPingFailure.TIMEOUT, state.latestResult?.failure)
        assertNull(state.latestResult?.wireGuardHandshake)
    }
}
