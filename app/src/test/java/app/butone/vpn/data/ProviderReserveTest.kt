package app.butone.vpn.data

import org.junit.Assert.*
import org.junit.Test

class ProviderReserveTest {
    @Test fun shorterMirrorKeepsFreshRoutesFirst() {
        val fresh = "proxies:\n    - name: new\n        nested:\n            - other\n"
        val old = "proxies:\n    - name: old1\n    - name: old2\n"
        assertEquals(1, ProviderReserve.count(fresh))
        assertEquals(2, ProviderReserve.count(old))
        assertEquals(fresh + "    - name: old1\n    - name: old2\n", ProviderReserve.combine(fresh, old))
        assertNull(ProviderReserve.combine("rules:\n", old))
        assertNull(ProviderReserve.combine(fresh, "old"))
    }
}
