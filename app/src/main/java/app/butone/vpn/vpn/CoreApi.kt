package app.butone.vpn.vpn

import core.Core
import kotlinx.coroutines.async
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/** Minimal client for Mihomo's REST controller on 127.0.0.1. */
class CoreApi(private val secret: String) {

    data class Candidate(
        val name: String,
        val provider: String,
        val delayMs: Int,
        /** 0 regular, 1 restricted/white-list, 2 unnamed or reserve. */
        val pool: Int,
        val protocol: String,
    ) {
        /** Stable identity for reputation; display names can be identical across sources. */
        val id: String = PROFILE_SUFFIX.find(name)?.groupValues?.get(1) ?: "$provider|$name"
    }

    data class ConnectionBytes(val upload: Long, val download: Long)

    data class CandidateDiagnosis(
        val candidate: Candidate,
        val target: String,
        val dns: String,
        val tcp: String,
        val proxy: String,
        val tls: String,
        val https: String,
        val httpCode: Int,
        val delayMs: Int?,
    )

    data class TrafficSnapshot(
        val proxied: Map<String, ConnectionBytes>,
        val uploadOnlyProxied: Int,
        val stalledDnsConnections: Int,
    )

    fun currentNode(): String? {
        val group = JSONObject(get("/proxies/${enc(ConfigBuilder.AUTO_GROUP)}"))
        return group.optString("now").ifEmpty { null }
    }

    /** All unique candidates, including ones not yet tested on this connection. */
    fun candidates(providerNames: Set<String>): List<Candidate> {
        val result = linkedMapOf<String, Candidate>()
        val providers = JSONObject(get("/providers/proxies")).getJSONObject("providers")
        for (key in providers.keys()) {
            if (key !in providerNames) continue
            val proxies = providers.getJSONObject(key).optJSONArray("proxies") ?: continue
            for (i in 0 until proxies.length()) {
                val proxy = proxies.getJSONObject(i)
                val name = proxy.optString("name")
                if (name.isBlank()) continue
                val candidate = Candidate(name, key, lastDelay(proxy) ?: 0, pool(key, name), proxy.optString("type"))
                val previous = result[candidate.id]
                if (previous == null || sourcePriority(candidate.provider) < sourcePriority(previous.provider)) {
                    result[candidate.id] = candidate
                }
            }
        }
        return result.values.toList()
    }

    /** Selects the exact provider node in our selector group. */
    fun selectNode(name: String) {
        request(
            "PUT",
            "/proxies/${enc(ConfigBuilder.AUTO_GROUP)}",
            JSONObject().put("name", name).toString(),
        )
    }

    /**
     * A single captive-portal URL can fail while the tunnel is healthy. Require
     * independent destinations before treating the selected path as alive.
     */
    suspend fun probeSelectedQuorum(candidate: Candidate): Boolean = kotlinx.coroutines.coroutineScope {
        PROBE_TARGETS.indices.map { index ->
            async { probeCandidate(candidate, index, 2500) != null }
        }.count { it.await() } >= 2
    }

    /** Tests a provider-owned node without changing the user's AUTO selector. */
    fun probeCandidate(candidate: Candidate, destination: Int, timeoutMs: Int = 2200): Int? {
        val (url, status) = PROBE_TARGETS[destination % PROBE_TARGETS.size]
        val path = "/providers/proxies/${enc(candidate.provider)}/${enc(candidate.name)}"
        return measuredDelay(path, "healthcheck", url, status, timeoutMs, reportControllerFailure = true)
    }

    fun diagnoseCandidate(candidate: Candidate, destination: Int): CandidateDiagnosis {
        val data = JSONObject(Core.diagnoseCandidate(candidate.provider, candidate.name, destination))
        val https = data.getString("https")
        return CandidateDiagnosis(
            candidate, data.optString("target"), data.getString("dns"), data.getString("tcp"),
            data.getString("proxy"), data.getString("tls"), https, data.optInt("http"),
            data.optInt("delay_ms").takeIf { https == "ok" && it > 0 },
        )
    }

    private fun measuredDelay(
        path: String,
        action: String,
        url: String,
        status: Int,
        timeoutMs: Int,
        reportControllerFailure: Boolean = false,
    ): Int? =
        runCatching {
            val delay = JSONObject(get("$path/$action?url=${enc(url)}&timeout=$timeoutMs&expected=$status", timeoutMs + 750))
                .getInt("delay")
            // Mihomo can return a delay on a status mismatch. Its per-URL
            // state confirms the response matched the destination's expected status.
            val verified = JSONObject(get(path, 1000)).optJSONObject("extra")
                ?.optJSONObject(url)?.optBoolean("alive") == true
            delay.takeIf { verified && it > 0 }
        }.getOrElse { error ->
            if (reportControllerFailure && error is ConnectException) throw error
            null
        }

    /** Raw /connections: totals plus every live connection with its inbound type and chain. */
    fun connections(): JSONObject = JSONObject(get("/connections"))

    /**
     * Keep byte counters keyed by proxied connection so DIRECT traffic cannot
     * mask an unresponsive tunnel.
     */
    fun trafficSnapshot(selectedNode: String? = null): TrafficSnapshot {
        val root = connections()
        val items = root.optJSONArray("connections")
        val proxied = mutableMapOf<String, ConnectionBytes>()
        var uploadOnly = 0
        var stalledDns = 0
        if (items != null) {
            for (i in 0 until items.length()) {
                val connection = items.optJSONObject(i) ?: continue
                val chains = connection.optJSONArray("chains")
                var throughVpn = false
                if (chains != null) {
                    for (j in 0 until chains.length()) {
                        val chain = chains.optString(j)
                        if (chain == ConfigBuilder.AUTO_GROUP || chain == selectedNode) {
                            throughVpn = true
                            break
                        }
                    }
                }
                if (!throughVpn) continue
                val uploaded = connection.optLong("upload")
                val downloaded = connection.optLong("download")
                val id = connection.optString("id")
                if (id.isNotEmpty()) proxied[id] = ConnectionBytes(uploaded, downloaded)
                if (uploaded > 0L && downloaded == 0L) {
                    uploadOnly++
                    val metadata = connection.optJSONObject("metadata")
                    val host = metadata?.optString("host").orEmpty().lowercase()
                    if (host in DNS_HOSTS) stalledDns++
                }
            }
        }
        return TrafficSnapshot(
            proxied = proxied,
            uploadOnlyProxied = uploadOnly,
            stalledDnsConnections = stalledDns,
        )
    }

    /** Close only connections pinned to the dead node; DIRECT traffic is preserved. */
    fun closeConnectionsThrough(node: String): Int {
        val items = connections().optJSONArray("connections") ?: return 0
        val ids = mutableListOf<String>()
        for (i in 0 until items.length()) {
            val connection = items.optJSONObject(i) ?: continue
            val chains = connection.optJSONArray("chains") ?: continue
            var usesNode = false
            for (j in 0 until chains.length()) {
                if (chains.optString(j) == node) {
                    usesNode = true
                    break
                }
            }
            if (usesNode) connection.optString("id").takeIf { it.isNotEmpty() }?.let(ids::add)
        }
        var closed = 0
        for (id in ids) {
            runCatching { request("DELETE", "/connections/${enc(id)}") }
                .onSuccess { closed++ }
        }
        return closed
    }

    /** Makes a file provider re-read its file. */
    fun reloadProvider(name: String) {
        request("PUT", "/providers/proxies/${enc(name)}", timeoutMs = 15_000)
    }

    private fun lastDelay(proxy: JSONObject): Int? {
        val history = proxy.optJSONArray("history") ?: return null
        if (history.length() == 0) return null
        return history.getJSONObject(history.length() - 1).optInt("delay", 0)
    }

    private fun get(path: String, timeoutMs: Int = 5000) = request("GET", path, timeoutMs = timeoutMs)

    private fun request(method: String, path: String, body: String? = null, timeoutMs: Int = 5000): String {
        val conn = URL("http://127.0.0.1:${ConfigBuilder.CONTROLLER_PORT}$path")
            .openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 2_000
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("Authorization", "Bearer $secret")
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        return try {
            val status = conn.responseCode
            val body = (if (status in 200..299) conn.inputStream else conn.errorStream)
                ?.use { it.readBytes().toString(Charsets.UTF_8) }
                .orEmpty()
            if (status !in 200..299) throw IOException("Core API $status: ${body.take(300)}")
            body
        } finally {
            conn.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun pool(provider: String, name: String): Int = when {
        provider == "ru_white" || provider.contains("white") -> 1
        provider == "ru_other" && !hasCountryFlag(name) -> 2
        provider == "ru_mobile" || provider == "ru_other" -> 0
        else -> 2
    }

    private fun hasCountryFlag(value: String): Boolean =
        value.codePoints().anyMatch { it in 0x1F1E6..0x1F1FF }

    companion object {
        private val PROFILE_SUFFIX = Regex(" \\[#([0-9a-f]{24})]$")
        private val FLAG = Regex("[\\x{1F1E6}-\\x{1F1FF}]{2}")
        private val COUNTRY_CODES = Locale.getISOCountries().toSet()
        private val RUSSIAN = Locale.forLanguageTag("ru")
        private val UNKNOWN_REGION = ServerRegion("", "Страна неизвестна", "🌐")

        private fun sourcePriority(provider: String) = when (provider) {
            "ru_mobile" -> 0
            "ru_other" -> 1
            "ru_white" -> 2
            "ru_vless_full" -> 3
            "global_reserve" -> 4
            else -> 5
        }

        private fun region(code: String): ServerRegion {
            val flag = code.map { String(Character.toChars(0x1F1E6 + (it - 'A'))) }.joinToString("")
            return ServerRegion(code, Locale("", code).getDisplayCountry(RUSSIAN), flag)
        }

        // A feed can put its handle in any field. Only a real ISO flag or
        // a country confirmed through the actual proxy is a location.
        private fun location(raw: String, exit: String?): Pair<ServerRegion, String?> {
            val match = FLAG.findAll(raw).mapNotNull { flag ->
                val code = flag.value.codePoints().toArray()
                    .joinToString("") { ('A'.code + it - 0x1F1E6).toChar().toString() }
                if (code in COUNTRY_CODES) flag to code else null
            }.firstOrNull()
            val code = exit?.takeIf { it in COUNTRY_CODES } ?: match?.second
                ?: return UNKNOWN_REGION to null
            val city = match?.takeIf { it.second == code }?.let {
                raw.substring(it.first.range.last + 1).replace(PROFILE_SUFFIX, "")
                    .substringBefore('|').replace('，', ',').substringAfter(',', "").trim()
                    .takeIf { text -> text.length in 1..42 && text.all { c ->
                        c.isLetter() || c in " -.'’"
                    } }
            }
            return region(code) to city
        }

        fun verifiedServer(candidate: Candidate, exit: String? = null): VerifiedServer {
            val (region, city) = location(candidate.name, exit)
            val fingerprint = PROFILE_SUFFIX.find(candidate.name)?.groupValues?.get(1)
                ?: candidate.id.hashCode().toUInt().toString(16).padStart(8, '0')
            val displayCode = "${region.code.ifEmpty { "SR" }}-${fingerprint.take(8).uppercase(Locale.ROOT)}"
            return VerifiedServer(candidate.id, region, city, displayCode, candidate.delayMs)
        }

        private val PROBE_TARGETS = listOf(
            "https://www.gstatic.com/generate_204" to 204,
            "https://cp.cloudflare.com/generate_204" to 204,
            "https://www.apple.com/library/test/success.html" to 200,
        )
        private val DNS_HOSTS = setOf(
            "dns.google",
            "cloudflare-dns.com",
            "dns.quad9.net",
        )

        fun prettyName(raw: String, exit: String? = null): String {
            val (region, city) = location(raw, exit)
            if (region.code.isEmpty()) return region.country
            return region.flag + " " + region.country + (city?.let { ", $it" } ?: "")
        }
    }
}
