package app.butone.vpn.vpn

import kotlin.math.pow

/** Rules for replacing a usable route. User requests and confirmed outages
 * are handled separately. Latency is an HTTPS measurement, not ICMP. */
internal object RouteQuality {
    fun hold(ms: Int, services: Int) = ms in 1..300 && services == 4

    fun improve(activeMs: Int, activeOk: Int, otherMs: Int, otherOk: Int,
                badReports: Int, ageMs: Long, manual: Boolean): Boolean {
        if (manual || otherOk != 4 || otherMs <= 0 || hold(activeMs, activeOk)) return false
        if (activeOk < 4) return badReports >= 2 && ageMs >= 10_000
        return ageMs >= 45_000 && otherMs < activeMs &&
            (otherMs <= 300 || otherMs.toLong() * 5 <= activeMs.toLong() * 4)
    }
}

/** Exponentially weighted local observations. Neutral after a long absence.
 * The caller partitions histories by Android upstream transport. */
internal class RouteHistory {
    private data class Estimate(val score: Double, val updated: Long)
    private val values = mutableMapOf<String, Estimate>()
    private val changed = mutableSetOf<String>()

    fun restore(data: Map<String, *>, now: Long) {
        data.forEach { (key, raw) ->
            val fields = (raw as? String)?.split(',') ?: return@forEach
            val whenMs = fields.firstOrNull()?.toLongOrNull() ?: return@forEach
            val score = fields.getOrNull(1)?.toDoubleOrNull() ?: return@forEach
            if (now - whenMs in 0..LIFETIME && score in -120.0..120.0) values[key] = Estimate(score, whenMs)
            else changed += key
        }
    }

    private fun score(key: String, now: Long): Double {
        val value = values[key] ?: return 0.0
        val age = (now - value.updated).coerceAtLeast(0)
        if (age > LIFETIME) return 0.0
        return value.score * 0.5.pow(age.toDouble() / HALF_LIFE)
    }

    private fun group(c: CoreApi.Candidate) = "group:" + c.provider + ":" + c.protocol

    fun observe(c: CoreApi.Candidate, ms: Int?, services: Int?, now: Long, dropped: Boolean = false) {
        val sample = when {
            dropped -> -120.0
            ms == null -> -45.0
            services == null -> 25.0
            else -> services * 30.0 - 20.0
        } - if (ms == null) 0.0 else (ms / 60.0).coerceAtMost(35.0)
        fun update(key: String, weight: Double) {
            val value = score(key, now) * (1 - weight) + sample * weight
            values[key] = Estimate(value, now)
            changed += key
        }
        // A never-working ID costs no persistent storage. Its source/transport
        // still contributes to the order in which new profiles are explored.
        if ('|' !in c.id && (ms != null || dropped || c.id in values)) {
            update(c.id, when {
                dropped -> 0.8
                ms == null -> 0.65
                services == null -> 0.15
                else -> 0.45
            })
        }
        update(group(c), 0.06)
    }

    fun priority(c: CoreApi.Candidate, now: Long): Double =
        score(c.id, now) + score(group(c), now) * 0.2

    fun learnedProfiles() = values.keys.count { !it.startsWith("group:") }

    fun drain(): Map<String, String?> {
        val updates = changed.associateWith { key -> values[key]?.let { "${it.updated},${it.score}" } }
        changed.clear()
        return updates
    }

    companion object {
        const val HALF_LIFE = 12 * 60 * 60 * 1000L
        const val LIFETIME = 7 * 24 * 60 * 60 * 1000L
    }
}
