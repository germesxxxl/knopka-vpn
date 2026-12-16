package app.butone.vpn.vpn

import android.content.Context

/** Per-network circuit breaker: repeatedly bad nodes are temporarily skipped. */
class NodeReputation(context: Context, private val network: String) {
    private val prefs = context.getSharedPreferences("node_reputation_v2", Context.MODE_PRIVATE)
    private val transport = network.substringBefore('_')

    fun isCoolingDown(node: String): Boolean = cooldownUntil(node) > System.currentTimeMillis()

    fun recordFailure(node: String): Long {
        val key = key(node)
        val failures = prefs.getInt("${key}_failures", 0) + 1
        val pause = when (failures) {
            1 -> 2 * 60_000L
            2 -> 30 * 60_000L
            3 -> 6 * 60 * 60_000L
            else -> 24 * 60 * 60_000L
        }
        prefs.edit()
            .putInt("${key}_failures", failures)
            .putLong("${key}_until", System.currentTimeMillis() + pause)
            .apply()
        return pause
    }

    fun recordSuccess(node: String) {
        val key = key(node)
        prefs.edit()
            .remove("${key}_failures")
            .remove("${key}_until")
            .apply()
    }

    fun remember(node: String) {
        if ('|' in node) return
        val editor = prefs.edit()
        for (key in listOf(network, transport).distinct()) {
            val ids = (listOf(node) + recentFor(key)).distinct().take(4)
            editor.putString("recent_$key", ids.joinToString("|"))
        }
        editor.apply()
    }

    fun recent(): List<String> = (recentFor(network) + recentFor(transport)).distinct()

    private fun recentFor(key: String) =
        prefs.getString("recent_$key", "").orEmpty().split('|').filter { it.isNotEmpty() }

    private fun cooldownUntil(node: String) = prefs.getLong("${key(node)}_until", 0L)

    // Retry nodes rejected under the older, tighter probe timeouts.
    private fun key(node: String) = "probes_v3_${network}_$node"

}
