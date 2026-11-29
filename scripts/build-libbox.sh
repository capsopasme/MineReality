#!/usr/bin/env bash
# 从 sing-box 源码编译精简版 libbox.aar，输出到 app/libs/libbox.aar。
#
# 依赖：Go（版本以 sing-box go.mod 为准）、JDK 17+、Android SDK + NDK。
# 用法：scripts/build-libbox.sh            # 自动拉取源码到 build/sing-box
#       SING_BOX_SRC=/path scripts/build-libbox.sh   # 使用已有源码目录
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

prop() { grep -E "^$1=" libbox.properties | head -1 | cut -d= -f2-; }

SING_BOX_VERSION="$(prop SING_BOX_VERSION)"
GOMOBILE_VERSION="$(prop GOMOBILE_VERSION)"
NDK_VERSION="$(prop NDK_VERSION)"
ANDROID_API="$(prop ANDROID_API)"
TARGET="$(prop TARGET)"
TAGS="$(prop TAGS)"

SRC="${SING_BOX_SRC:-$ROOT/build/sing-box}"
OUT="$ROOT/app/libs/libbox.aar"

if [ ! -d "$SRC/.git" ]; then
  echo ">> 拉取 sing-box v$SING_BOX_VERSION"
  rm -rf "$SRC"
  git clone --depth 1 -b "v$SING_BOX_VERSION" https://github.com/SagerNet/sing-box "$SRC"
fi

# Android SDK / NDK
: "${ANDROID_HOME:=${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -f "$ANDROID_NDK_HOME/source.properties" ]; then
  ANDROID_NDK_HOME="$ANDROID_HOME/ndk/$NDK_VERSION"
fi
if [ ! -f "$ANDROID_NDK_HOME/source.properties" ]; then
  echo "!! 找不到 NDK $NDK_VERSION（ANDROID_NDK_HOME=$ANDROID_NDK_HOME）" >&2
  exit 1
fi
export ANDROID_HOME ANDROID_NDK_HOME

# gomobile / gobind（SagerNet 维护的分支，版本与上游 Makefile 一致）
GOBIN="$(go env GOPATH)/bin"
export PATH="$GOBIN:$PATH"
go install "github.com/sagernet/gomobile/cmd/gomobile@$GOMOBILE_VERSION"
go install "github.com/sagernet/gomobile/cmd/gobind@$GOMOBILE_VERSION"

# 与上游 cmd/internal/build_shared/flags.go 保持一致（release 模式）
LDFLAGS="-X github.com/sagernet/sing-box/constant.Version=$SING_BOX_VERSION"
LDFLAGS="$LDFLAGS -X runtime.godebugDefault=multipathtcp=0,tlssha1=1"
LDFLAGS="$LDFLAGS -checklinkname=0 -s -w -buildid="

mkdir -p "$(dirname "$OUT")"
cd "$SRC"
echo ">> gomobile bind  target=$TARGET api=$ANDROID_API tags=$TAGS"
gomobile bind -v \
  -o "$OUT" \
  -target "$TARGET" \
  -androidapi "$ANDROID_API" \
  -javapkg=io.nekohasekai \
  -libname=box \
  -ldflags "$LDFLAGS" \
  -tags "$TAGS" \
  ./experimental/libbox

rm -f "$ROOT/app/libs/libbox-sources.jar" "${OUT%.aar}-sources.jar"
ls -lh "$OUT"
