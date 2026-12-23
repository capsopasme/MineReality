#!/usr/bin/env bash
# 核对国内 IP 列表：不带参数时核对 App 资源里的那份（连同 geoip.properties 记录的哈希）。
# 列表错了后果很直接：漏了会产生回国流量，多了会拦掉境外网站，所以用一批已知地址逐个验证。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CLI="$ROOT/build/sing-box-cli"
FILE="${1:-$ROOT/app/src/main/assets/geoip-cn.srs}"

if [ $# -eq 0 ]; then
  want="$(grep -E '^GEOIP_SHA256=' "$ROOT/geoip.properties" | cut -d= -f2-)"
  [ "$(sha256sum "$FILE" | cut -d' ' -f1)" = "$want" ] || { echo "!! $FILE 与 geoip.properties 记录的哈希不符" >&2; exit 1; }
fi

failed=0
expect() { # expect yes|no 地址...
  local want="$1" have ip; shift
  for ip in "$@"; do
    if "$CLI" rule-set match "$FILE" "$ip" -f binary 2>&1 | grep -q 'match rules'; then have=yes; else have=no; fi
    [ "$have" = "$want" ] || { echo "!! $ip 应为 $want，实际 $have" >&2; failed=1; }
  done
}
# 国内：三大运营商、阿里 / 腾讯 / 百度、公共 DNS、IPv6
expect yes 223.5.5.5 119.29.29.29 114.114.114.114 180.101.49.11 110.242.68.66 47.103.24.1 218.30.118.6 112.80.248.75 2400:3200::1
# 境外：公共 DNS、Google、Telegram、Cloudflare、GitHub、Apple、香港与新加坡的阿里 / 腾讯云
expect no 1.1.1.1 8.8.8.8 142.250.72.1 149.154.167.50 104.16.0.1 20.205.243.166 17.253.144.10 47.242.0.1 43.128.0.1 2606:4700::1111
[ "$failed" -eq 0 ] && echo "国内 IP 列表核对通过（$(stat -c %s "$FILE") 字节）"
exit "$failed"
