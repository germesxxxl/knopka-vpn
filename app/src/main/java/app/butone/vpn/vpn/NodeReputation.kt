package app.butone.vpn.vpn

import android.content.Context

/** Per-network circuit breaker: repeatedly bad nodes are temporarily skipped. */
class NodeReputation(context: Context, private val network: String) {
    private val prefs = context.getSharedPreferences("node_reputation_v2", Context.MODE_PRIVATE)

    fun isCoolingDown(node: String): Boolean = cooldownUntil(node) > System.currentTimeMillis()

    fun cooldownRemainingMs(node: String): Long =
        (cooldownUntil(node) - System.currentTimeMillis()).coerceAtLeast(0)

    fun recordFailure(node: String): Long {
        val key = key(node)
        val failures = prefs.getInt("${key}_failures", 0) + 1
        val penalty = (prefs.getInt("${key}_penalty", 0) + 2).coerceAtMost(MAX_PENALTY)
        val pause = when (failures) {
            1 -> 2 * 60_000L
            2 -> 30 * 60_000L
            3 -> 6 * 60 * 60_000L
            else -> 24 * 60 * 60_000L
        }
        prefs.edit()
            .putInt("${key}_failures", failures)
            .putInt("${key}_penalty", penalty)
            .putLong("${key}_until", System.currentTimeMillis() + pause)
            .apply()
        return pause
    }

    fun recordSuccess(node: String) {
        val key = key(node)
        val penalty = (prefs.getInt("${key}_penalty", 0) - 1).coerceAtLeast(0)
        prefs.edit()
            .putInt("${key}_failures", 0)
            .putInt("${key}_penalty", penalty)
            .remove("${key}_until")
            .apply()
    }

    fun remember(node: String) {
        if ('|' in node) return
        val ids = (listOf(node) + recent()).distinct().take(4)
        prefs.edit().putString("recent_$network", ids.joinToString("|")).apply()
    }

    fun recent(): List<String> =
        prefs.getString("recent_$network", "").orEmpty().split('|').filter { it.isNotEmpty() }

    /** Long-term flakiness score; one lucky success no longer erases all history. */
    fun penalty(node: String): Int = prefs.getInt("${key(node)}_penalty", 0)

    private fun cooldownUntil(node: String) = prefs.getLong("${key(node)}_until", 0L)

    private fun key(node: String) = "${network}_$node"

    companion object {
        private const val MAX_PENALTY = 20
    }
}
