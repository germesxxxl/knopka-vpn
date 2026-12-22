package app.butone.vpn.data

/** Only accepts the proxy-only output of the native YAML encoder. */
internal object ProviderReserve {
    private const val HEADER = "proxies:\n"
    private val item = Regex("(?m)^    - ")

    fun count(text: String): Int = item.findAll(text).count()

    fun combine(current: String, previous: String): String? {
        if (!current.startsWith(HEADER) || !previous.startsWith(HEADER)) return null
        if (!current.endsWith('\n') || !previous.endsWith('\n')) return null
        return current + previous.removePrefix(HEADER)
    }
}
