package app.butone.vpn.vpn

import org.junit.Assert.*
import org.junit.Test

class QualityTest {
    private val a = CoreApi.Candidate("A [#0123456789abcdef01234567]", "s", 0, 0, "Vless")
    private val b = a.copy(name = "B [#0123456789abcdef01234568]")

    @Test fun protectFastRoutesAndPinnedSelection() {
        for (ms in listOf(1, 50, 100, 299, 300)) {
            assertFalse(RouteQuality.improve(ms, 4, 1, 4, 0, 120_000L, false))
        }
        assertFalse(RouteQuality.improve(600, 4, 90, 4, 0, 60_000L, true))
        assertFalse(RouteQuality.improve(600, 2, 90, 4, 2, 60_000L, true))
    }

    @Test fun requireServiceCoverageAndSignificantImprovement() {
        assertTrue(RouteQuality.improve(301, 4, 300, 4, 0, 45_000L, false))
        assertTrue(RouteQuality.improve(600, 4, 480, 4, 0, 45_000L, false))
        assertFalse(RouteQuality.improve(600, 4, 481, 4, 0, 45_000L, false))
        assertFalse(RouteQuality.improve(600, 4, 99, 4, 0, 44_999L, false))
        for (ok in 0..3) assertFalse(RouteQuality.improve(600, 2, 20, ok, 2, 70_000L, false))
        assertFalse(RouteQuality.improve(120, 3, 100, 4, 1, 70_000L, false))
        assertTrue(RouteQuality.improve(120, 3, 330, 4, 2, 10_000L, false))
    }

    @Test fun persistenceDecayOutageAndNetworkIsolation() {
        val wifi = RouteHistory()
        val mobile = RouteHistory()
        val time = 1_000L
        repeat(4) {
            wifi.observe(a, 100, 4, time)
            wifi.observe(b, 600, 2, time)
        }
        assertTrue(wifi.priority(a, time) > wifi.priority(b, time))
        assertEquals(0.0, mobile.priority(a, time), 0.001)
        val restored = RouteHistory()
        restored.restore(wifi.drain(), time)
        assertEquals(wifi.priority(a, time), restored.priority(a, time), 0.001)
        assertEquals(wifi.priority(a, time) / 2, restored.priority(a, time + RouteHistory.HALF_LIFE), 0.001)
        restored.observe(a, null, null, time, dropped = true)
        assertTrue(restored.priority(a, time) < restored.priority(b, time))
        assertEquals(0.0, restored.priority(a, time + RouteHistory.LIFETIME + 1), 0.001)
        assertTrue(wifi.drain().isEmpty())
    }

    @Test fun bulkFailuresOnlyTrackSourceAndProtocol() {
        val history = RouteHistory()
        repeat(6000) {
            history.observe(a.copy(name = "p [#" + it.toString().padStart(24, '0') + "]"), null, null, 1000)
        }
        val update = history.drain()
        assertEquals(setOf("group:s:Vless"), update.keys)
    }
}
