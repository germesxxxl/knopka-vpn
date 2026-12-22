package app.butone.vpn.vpn

import android.content.Context

/** Recent failures lower search priority on this network without excluding a route. */
class NodeReputation(context: Context, private val network: String) {
    private val prefs = context.getSharedPreferences("node_reputation_v2", Context.MODE_PRIVATE)
    private val transport = network.substringBefore('_')

    fun isCoolingDown(node: String): Boolean = cooldownUntil(node) > System.currentTimeMillis()

    fun recordFailure(node: String): Long {
        val key = key(node)
        val failures = prefs.getInt("${key}_failures", 0) + 1
        val pause = when (failures) {
            1 -> 90_000L
            2 -> 5 * 60_000L
            else -> 15 * 60_000L
        }
        prefs.edit()
            .putInt("${key}_failures", failures)
            .putLong("${key}_until", System.currentTimeMillis() + pause)
            .apply()
        return pause
    }

    fun recordSuccess(node: String) {
        val key = key(node)
        if (!prefs.contains("${key}_failures")) return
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
            editor.putString("verified_recent_$key", ids.joinToString("|"))
        }
        editor.apply()
    }

    fun forget(node: String) {
        val editor = prefs.edit()
        for (key in listOf(network, transport).distinct()) {
            editor.putString("verified_recent_$key", recentFor(key).filterNot { it == node }.joinToString("|"))
        }
        editor.apply()
    }

    fun recent(): List<String> = (recentFor(network) + recentFor(transport)).distinct()

    fun nextExplorationOffset(): Int {
        val key = "exploration_offset_$transport"
        val offset = prefs.getInt(key, 0).coerceIn(0, 65_535)
        prefs.edit().putInt(key, (offset + 1) % 65_536).apply()
        return offset
    }

    private fun recentFor(key: String) =
        prefs.getString("verified_recent_$key", "").orEmpty().split('|').filter { it.isNotEmpty() }

    private fun cooldownUntil(node: String) = prefs.getLong("${key(node)}_until", 0L)

    // Older versions penalized probes with different validation and search budgets.
    private fun key(node: String) = "probes_v4_${network}_$node"

}
