package app.butone.vpn.vpn

/** Keeps recently verified routes, mobile-capable transports and independent
 * sources in the opening batches. All candidates still need a live check. */
internal object SearchOrder {
    fun rank(
        valid: List<CoreApi.Candidate>,
        preferred: List<String>,
        cellular: Boolean,
        offset: Int,
    ): List<CoreApi.Candidate> {
        val byId = valid.associateBy { it.id }
        val ordered = linkedMapOf<String, CoreApi.Candidate>()
        fun add(node: CoreApi.Candidate) { ordered.putIfAbsent(node.id, node) }
        val recent = preferred.mapNotNull(byId::get)
        recent.take(3).forEach(::add)
        val groups = valid.filterNot { it.id in preferred }
            .sortedBy { it.pool }
            .groupBy { it.provider to it.protocol }
            .mapValues { (key, nodes) ->
                // Keep one Russia-tested Hysteria2 option first. Cycle the other
                // heads so restarting cannot keep probing the same first page.
                val start = if (key == ("ru_other" to "Hysteria2")) 0 else offset % nodes.size
                ArrayDeque(nodes.drop(start) + nodes.take(start))
            }
        if (cellular) {
            groups.filterKeys { it.second == "Hysteria2" }.values.take(5).forEach { add(it.first()) }
            groups.values.filter { it.first().pool == 1 }.take(2).forEach { add(it.first()) }
        }
        groups.values.map { it.first() }.distinctBy { it.protocol }.forEach(::add)
        recent.forEach(::add)
        val queues = ArrayDeque(groups.values)
        while (queues.isNotEmpty()) {
            val queue = queues.removeFirst()
            add(queue.removeFirst())
            if (queue.isNotEmpty()) queues.addLast(queue)
        }
        return ordered.values.toList()
    }

    fun extend(
        planned: MutableSet<String>, fresh: Set<String>, eligible: List<CoreApi.Candidate>,
        budget: Int, head: Int, offset: Int,
    ) {
        val slots = budget - planned.size
        if (slots <= 0) return
        val candidates = eligible.filterNot { it.id in planned || it.id in fresh }
        val priority = candidates.take(minOf(slots, (head - planned.size).coerceAtLeast(0)))
        planned += priority.map { it.id }
        val tail = candidates.drop(priority.size)
        val count = minOf(slots - priority.size, tail.size)
        if (count == 0) return
        // The first wave keeps the best-known choices. Sample the whole
        // remaining catalogue and shift the sample on the next search.
        repeat(count) { index ->
            val position = (offset + index * tail.size / count) % tail.size
            planned += tail[position].id
        }
    }
}
