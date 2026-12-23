#!/usr/bin/env bash
# 用与 App 同版本、同编译标签的 sing-box 校验 ConfigBuilder 生成的配置。
# 先运行 ./gradlew testReleaseUnitTest（写出样例）和 scripts/build-libbox.sh（编出 build/sing-box-cli）。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CLI="$ROOT/build/sing-box-cli"
SAMPLES="$ROOT/app/build/config-samples"

want="$(grep -E '^SING_BOX_VERSION=' "$ROOT/libbox.properties" | cut -d= -f2-)"
have="$("$CLI" version | head -1 | awk '{print $NF}')"
if [ "$have" != "$want" ]; then
  echo "!! $CLI 是 $have，应为 $want：重新运行 scripts/build-libbox.sh" >&2
  exit 1
fi

shopt -s nullglob
files=("$SAMPLES"/*.json)
if [ "${#files[@]}" -eq 0 ]; then
  echo "!! $SAMPLES 里没有样例：先运行 ./gradlew testReleaseUnitTest" >&2
  exit 1
fi

bash "$ROOT/scripts/check-geoip.sh"

failed=0
for f in "${files[@]}"; do
  out="$("$CLI" check -c "$f" 2>&1)" && status=0 || status=$?
  # 弃用提示也算失败：下一个大版本就会变成错误
  if [ "$status" -ne 0 ] || grep -qi deprecated <<<"$out"; then
    echo "!! $(basename "$f")"
    echo "$out"
    failed=1
  fi
done
[ "$failed" -eq 0 ] && echo "sing-box $have：${#files[@]} 份配置全部通过"
exit "$failed"
