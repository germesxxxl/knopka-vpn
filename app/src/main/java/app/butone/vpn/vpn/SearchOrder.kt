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
        recent.forEach(::add)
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
            groups.filterKeys { it.second == "Hysteria2" }.values.forEach { add(it.first()) }
            groups.values.filter { it.first().pool == 1 }.forEach { add(it.first()) }
        }
        groups.values.map { it.first() }.distinctBy { it.protocol }.forEach(::add)
        val queues = ArrayDeque(groups.values)
        while (queues.isNotEmpty()) {
            val queue = queues.removeFirst()
            add(queue.removeFirst())
            if (queue.isNotEmpty()) queues.addLast(queue)
        }
        return ordered.values.toList()
    }
}

/** A split verdict needs a third independent destination. Two matching
 * answers already decide the outcome without spending another request. */
internal inline fun quorumLatency(a: Int?, b: Int?, third: () -> Int?): Int? {
    if (a == null && b == null) return null
    val first = a ?: checkNotNull(b)
    val second = if (a != null && b != null) b else third() ?: return null
    return (first + second) / 2
}

/** One pass per network. Only a completed probe consumes a queue entry.
 * The queue survives a controller restart and reconciles by stable profile ID.
 */
internal class SearchQueue {
    private val pending = linkedMapOf<String, CoreApi.Candidate>()
    private val done = mutableSetOf<String>()
    val checked: Set<String> get() = done
    val total: Int get() = done.size + pending.size
    val hasPending: Boolean get() = pending.isNotEmpty()

    fun sync(ranked: List<CoreApi.Candidate>) {
        val available = ranked.filterNot { it.id in done }
        val added = available.filterNot { it.id in pending }
        val updated = available.associateBy { it.id }
        val retained = pending.keys.mapNotNull(updated::get)
        pending.clear()
        for (node in added) pending[node.id] = node
        for (node in retained) pending[node.id] = node
    }

    fun next(limit: Int, inFlight: (String) -> Boolean): List<CoreApi.Candidate> =
        pending.values.asSequence().filterNot { inFlight(it.id) }.take(limit).toList()

    fun isCurrent(candidate: CoreApi.Candidate): Boolean = pending[candidate.id] == candidate

    fun complete(id: String) {
        pending.remove(id)
        done += id
    }
}
