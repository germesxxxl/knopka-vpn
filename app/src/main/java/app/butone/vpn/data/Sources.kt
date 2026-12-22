package app.butone.vpn.data

import app.butone.vpn.BuildConfig

/**
 * A public, auto-updated Clash/Mihomo subscription. [urls] are mirrors of the
 * same file, tried in order; raw.githubusercontent.com is often blocked in
 * Russia, so it is not first.
 *
 * The provider [id] doubles as the Mihomo proxy-provider name and file name.
 */
data class Source(val id: String, val urls: List<String>)

object Sources {
    private fun igareck(path: String) = listOf(
        "https://raw.githack.com/igareck/vpn-configs-for-russia/main/$path",
        "https://cdn.jsdelivr.net/gh/igareck/vpn-configs-for-russia@main/$path",
        "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/$path",
        "https://gitlab.com/igareck/vpn-configs-for-russia/-/raw/main/$path",
        "https://codeberg.org/igareck/vpn-configs-for-russia/raw/branch/main/$path",
    )

    private fun radikal(path: String) = listOf(
        "https://raw.githack.com/0xRadikal/Free-v2ray-Configs/main/$path",
        "https://cdn.jsdelivr.net/gh/0xRadikal/Free-v2ray-Configs@main/$path",
        "https://raw.githubusercontent.com/0xRadikal/Free-v2ray-Configs/main/$path",
    )

    /**
     * Lists from github.com/igareck/vpn-configs-for-russia: nodes are re-tested
     * from a server in Russia every 2-4 hours. Mihomo's url-test then picks the
     * fastest one from the user's own network.
     */
    val bundled = listOf(
        // ~150 fastest mixed nodes for regular ("black list") blocking
        Source("ru_mobile", igareck("Export/Clash/RU_DIRECT/BLACK_VLESS_RUS_mobile_clash_rudirect.yaml")),
        // Full VLESS pool. It is intentionally a last-resort source: the
        // smaller mobile list is faster to scan, while this adds nodes that
        // fell outside its current top 150.
        Source("ru_vless_full", igareck("Export/Clash/RU_DIRECT/BLACK_VLESS_RUS_clash_rudirect.yaml")),
        // Hysteria2 / Trojan / VMess / SS fallback
        Source("ru_other", igareck("Export/Clash/RU_DIRECT/BLACK_SS%2BAll_RUS_clash_rudirect.yaml")),
        // Nodes that pass mobile-operator "white list" mode
        Source("ru_white", igareck("Export/Clash/GLOBAL/WHITE-CIDR-RU-checked-clash-global.yaml")),
        // Independently collected and multi-pass checked nodes. Kept as a
        // lazy last-resort pool because its tests are not performed in Russia.
        Source("global_reserve", radikal("fast/clash.yaml")),
        Source("fox_reserve", listOf("https://sub.foxdetector.com/en/top500/clash.yaml")),
    ) + if (BuildConfig.IS_TV) emptyList() else listOf(
        Source("ru_white_all", igareck("Export/Clash/GLOBAL/WHITE-CIDR-RU-all-clash-global.yaml")),
        Source("ru_white_sni", igareck("Export/Clash/GLOBAL/WHITE-SNI-RU-all-clash-global.yaml")),
        Source("radar", listOf("https://radarhub.top/clash.yaml")),
        Source("free_nodes", listOf("https://735754647.github.io/Free-Nodes/clash.yaml")),
    )
}
