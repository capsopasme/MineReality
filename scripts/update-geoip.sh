#!/usr/bin/env bash
# 把国内 IP 列表更新到上游最新版，核对后写进 App 资源与 geoip.properties。
# 需要先运行过 scripts/build-libbox.sh（用 build/sing-box-cli 校验内容）。发新版本前跑一次即可，App 自己不联网更新。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="$ROOT/build/sing-geoip"

if [ -d "$SRC/.git" ]; then
  git -C "$SRC" fetch -q --depth 1 origin rule-set
  git -C "$SRC" checkout -q FETCH_HEAD
else
  git clone -q --depth 1 -b rule-set https://github.com/SagerNet/sing-geoip "$SRC"
fi

# 先核对下载的文件，通过了才替换
"$ROOT/scripts/check-geoip.sh" "$SRC/geoip-cn.srs"
cp "$SRC/geoip-cn.srs" "$ROOT/app/src/main/assets/geoip-cn.srs"

commit="$(git -C "$SRC" rev-parse HEAD)"
date="$(git -C "$SRC" log -1 --format=%cd --date=format:%Y-%m-%d)"
sha="$(sha256sum "$SRC/geoip-cn.srs" | cut -d' ' -f1)"
sed -i -e "s/^GEOIP_COMMIT=.*/GEOIP_COMMIT=$commit/" -e "s/^GEOIP_DATE=.*/GEOIP_DATE=$date/" -e "s/^GEOIP_SHA256=.*/GEOIP_SHA256=$sha/" "$ROOT/geoip.properties"
echo "已更新到 $date（$commit）"
