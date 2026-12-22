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

    @Test fun expandWithoutRepeatingOrRestarting() {
        val nodes = (1..2565).map { CoreApi.Candidate("p$it", "ru_mobile", 0, 0, "Vless") }
        val fresh = nodes.take(10).map { it.id }.toSet()
        val plan = linkedSetOf<String>()
        SearchOrder.extend(plan, fresh, nodes, 72, 24, 5)
        val first = plan.toList()
        assertEquals(72, first.size)
        SearchOrder.extend(plan, fresh, nodes.filterNot { it.id in plan }, 144, 84, 5)
        assertEquals(144, plan.size)
        assertEquals(first, plan.take(72))
        assertTrue(plan.intersect(fresh).isEmpty())
        assertTrue(nodes.takeLast(100).any { it.id in plan })
    }
}
