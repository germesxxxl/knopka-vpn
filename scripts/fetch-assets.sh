#!/usr/bin/env bash
# Bundles rule sets and a snapshot of the server lists into the APK, so the
# first connect works offline / with GitHub blocked. Keep the subscription
# list in sync with app/src/main/java/app/butone/vpn/data/Sources.kt.
set -euo pipefail
cd "$(dirname "$0")/.."
A=app/src/main/assets
mkdir -p "$A/rules" "$A/subs"

RULES=https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/meta/geo
curl -fsSL --retry 3 -o "$A/rules/category-ru.mrs" "$RULES/geosite/category-ru.mrs"
curl -fsSL --retry 3 -o "$A/rules/geoip-ru.mrs"    "$RULES/geoip/ru.mrs"

IG=https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main
fetch() {  # id path
  curl -fsSL --retry 3 -o "$A/subs/$1.yaml" "$IG/$2"
  grep -q '^proxies:' "$A/subs/$1.yaml" || { echo "bad list: $1" >&2; exit 1; }
  echo "$1: $(grep -c '^  - name:\|^- name:' "$A/subs/$1.yaml" || true) entries"
}
fetch ru_mobile "Export/Clash/RU_DIRECT/BLACK_VLESS_RUS_mobile_clash_rudirect.yaml"
fetch ru_vless_full "Export/Clash/RU_DIRECT/BLACK_VLESS_RUS_clash_rudirect.yaml"
fetch ru_other  "Export/Clash/RU_DIRECT/BLACK_SS%2BAll_RUS_clash_rudirect.yaml"
fetch ru_white  "Export/Clash/GLOBAL/WHITE-CIDR-RU-checked-clash-global.yaml"

# MIT-licensed, multi-pass checked global reserve. It is intentionally lazy in
# ConfigBuilder and is used only after the Russia-tested pools are exhausted.
curl -fsSL --retry 3 -o "$A/subs/global_reserve.yaml" \
  "https://raw.githubusercontent.com/0xRadikal/Free-v2ray-Configs/main/fast/clash.yaml"
grep -q '^proxies:' "$A/subs/global_reserve.yaml" || { echo "bad list: global_reserve" >&2; exit 1; }
echo "global_reserve: $(grep -c '^  - name:\|^- name:' "$A/subs/global_reserve.yaml" || true) entries"

if curl -fsSL --max-time 15 --max-filesize 8388608 -o "$A/subs/fox_reserve.yaml" \
  "https://sub.foxdetector.com/en/top500/clash.yaml" &&
  grep -q '^proxies:' "$A/subs/fox_reserve.yaml"; then
  echo "fox_reserve: optional snapshot downloaded"
else
  rm -f "$A/subs/fox_reserve.yaml"
  echo "fox_reserve: optional snapshot unavailable"
fi

# Optional public subscriptions. Routing directives are discarded on import.
optional_snapshot() {
  local dest="$A/subs/$1.yaml"
  if curl -fsSL --proto '=https' --max-time 25 --max-filesize 8388608 -A 'clash.meta' -o "$dest" "$2" &&
    grep -q '^proxies:' "$dest"; then
    echo "$1: optional snapshot downloaded"
  else
    rm -f "$dest"
    echo "$1: optional snapshot unavailable"
  fi
}
optional_snapshot ru_white_all "$IG/Export/Clash/GLOBAL/WHITE-CIDR-RU-all-clash-global.yaml"
optional_snapshot ru_white_sni "$IG/Export/Clash/GLOBAL/WHITE-SNI-RU-all-clash-global.yaml"
optional_snapshot radar "https://radarhub.top/clash.yaml"
optional_snapshot free_nodes "https://735754647.github.io/Free-Nodes/clash.yaml"

date +%s > "$A/subs/snapshot-epoch.txt"
