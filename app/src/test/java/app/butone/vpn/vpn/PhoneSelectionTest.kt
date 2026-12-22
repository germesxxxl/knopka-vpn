package app.butone.vpn.vpn

import org.junit.Assert.*
import org.junit.Test

class PhoneSelectionTest {
    @Test fun labelNeverUsesSubscriptionHandle() {
        val name = "[global_reserve] CA 🇨🇦 | @Raydikalx | 92587A"
        assertEquals("🇨🇦 Канада", CoreApi.prettyName(name))
        assertEquals("Страна неизвестна", CoreApi.prettyName("🌐 | @Raydikalx | XX"))
        assertEquals("🇨🇦 Канада", CoreApi.prettyName(name, "ZZ"))
        assertEquals("🇩🇪 Германия", CoreApi.prettyName(name, "DE"))
        val node = CoreApi.Candidate("🇨🇦 Canada， Toronto | list", "test", 15, 2, "Vless")
        assertEquals("Toronto", CoreApi.verifiedServer(node).city)
        assertNull(CoreApi.verifiedServer(node, "DE").city)
        assertEquals("DE", CoreApi.verifiedServer(node, "DE").region.code)
    }

    @Test fun cellularMixReservesAndRotation() {
        val nodes = (1..200).map { CoreApi.Candidate("p$it", "ru_mobile", 0, 0, "Vless") } +
            listOf("ru_other", "radar", "fox_reserve", "free_nodes").map {
                CoreApi.Candidate(it, it, 0, 2, "Hysteria2")
            } + CoreApi.Candidate("w", "ru_white", 0, 1, "Vless")
        val preferred = nodes.take(5).map { it.id }
        val ordered = SearchOrder.rank(nodes, preferred, true, 0)
        assertEquals(nodes.size, ordered.distinct().size)
        assertEquals(nodes.first(), ordered.first())
        assertEquals(4, ordered.take(12).count { it.protocol == "Hysteria2" })
        assertTrue(nodes.last() in ordered.take(12))
        val rotated = SearchOrder.rank(nodes, preferred, true, 20)
        assertNotEquals(ordered.take(12), rotated.take(12))
        assertTrue(SearchOrder.rank(emptyList(), preferred, true, 0).isEmpty())
    }

    private fun nodes(count: Int) = (1..count).map {
        CoreApi.Candidate("p$it", "ru_mobile", 0, 0, "Vless")
    }

    @Test fun reportedCatalogRunsPastBothFormerLimits() {
        for (size in listOf(0, 1, 72, 144, 145, 168, 169, 4359, 4434)) {
            val catalog = nodes(size)
            val queue = SearchQueue()
            queue.sync(catalog)
            val observed = mutableSetOf<String>()
            while (queue.hasPending) {
                val batch = queue.next(12) { false }
                assertTrue(batch.size in 1..12)
                for (candidate in batch) {
                    assertTrue(observed.add(candidate.id))
                    queue.complete(candidate.id)
                }
                if (observed.size == 144 || observed.size == 168) {
                    // A provider reload or core restart must not replay old entries.
                    queue.sync(catalog.reversed())
                    if (observed.size < size) assertTrue(queue.next(12) { false }.isNotEmpty())
                }
                assertEquals(size, queue.total)
            }
            assertEquals(size, observed.size)
            assertEquals(observed, queue.checked)
            queue.sync(catalog)
            assertFalse(queue.hasPending)
        }
    }

    @Test fun refreshWhileSearchingWithOutstandingChecks() {
        val catalog = nodes(200)
        val queue = SearchQueue()
        queue.sync(catalog.take(180))
        val first = queue.next(12) { false }
        first.forEach { queue.complete(it.id) }
        val removed = queue.next(1) { false }.single()
        val changed = catalog.filterNot { it.id == removed.id }
        queue.sync(changed + changed)
        assertEquals(199, queue.total)
        val fresh = queue.next(12) { false }
        assertTrue(fresh.all { it in catalog.takeLast(20) })
        assertTrue(queue.next(12) { true }.isEmpty())
        assertTrue(queue.hasPending)
        val deferred = fresh.first()
        queue.next(200) { it == deferred.id }.forEach { queue.complete(it.id) }
        assertEquals(listOf(deferred), queue.next(12) { false })
        queue.complete(deferred.id)
        assertFalse(queue.hasPending)
        assertFalse(removed.id in queue.checked)
    }

    @Test fun changedLabelDuringProbeDoesNotSpendTheRoute() {
        val q = SearchQueue()
        val a = CoreApi.Candidate("old [#0123456789abcdef01234567]", "feed", 0, 0, "Vless")
        val b = a.copy(name = "new [#0123456789abcdef01234567]")
        assertEquals(a.id, b.id)
        q.sync(listOf(a))
        q.sync(listOf(b))
        assertFalse(q.isCurrent(a))
        assertTrue(q.isCurrent(b))
        assertEquals(b, q.next(1) { false }.single())
    }

    @Test fun rollingSearchFillsVacanciesWithoutRepeatingSlowChecks() {
        val catalog = nodes(8500)
        val q = SearchQueue()
        q.sync(catalog)
        val active = q.next(16) { false }.mapTo(mutableSetOf()) { it.id }
        val finished = active.last()
        active.remove(finished)
        q.complete(finished)
        assertEquals(catalog[16], q.next(1, active::contains).single())
        assertEquals(8499, q.next(8500) { false }.size)
        assertEquals(8500, q.total)
    }

    @Test fun quorumIgnoresOneBlockedSiteAndStopsOnlyWhenDecided() {
        assertEquals(1800, quorumLatency(3000, 600) { error("already passed") })
        assertNull(quorumLatency(null, null) { error("already failed") })
        assertEquals(2400, quorumLatency(null, 4200) { 600 })
        assertEquals(2400, quorumLatency(4200, null) { 600 })
        assertNull(quorumLatency(100, null) { null })
        assertNull(quorumLatency(null, 100) { null })
    }
}
