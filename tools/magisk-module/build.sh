#!/usr/bin/env bash
# 打包 MicMask 模块（系统权限 + 进程内供音）：bash tools/magisk-module/build.sh → build/micmask-privapp-module.zip
# 模块里不含 APK（刷入时从手机上已安装的 MicMask 复制），README.md / build.sh 不进 zip。
#
# 进程内供音的原生部分（Zygisk loader、后端、ShadowHook 辅助库）需要 NDK：
#   设了 ANDROID_NDK_HOME / ANDROID_NDK_ROOT（或 $ANDROID_HOME/ndk/<版本>）就编译并放进 zip；
#   没有 NDK 时只打系统权限部分并警告。MM_REQUIRE_ZYGISK=1（CI）时缺 NDK 或编译失败直接失败。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
OUT="$ROOT/build/micmask-privapp-module.zip"
STAGE="$ROOT/build/magisk-module-stage"
mkdir -p "$ROOT/build"
rm -rf "$OUT" "$STAGE"
mkdir -p "$STAGE"

cd "$HERE"
cp -r META-INF module.prop customize.sh system post-fs-data.sh service.sh uninstall.sh sepolicy.rule licenses "$STAGE/"

NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK" ] && [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk" ]; then
  NDK="$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -1 || true)"
fi
if [ -n "$NDK" ] && [ -f "$NDK/build/cmake/android.toolchain.cmake" ]; then
  echo "NDK: $NDK"
  python3 native/prepare_deps.py
  B="$ROOT/build/magisk-native"
  CMAKE="cmake"
  if [ -n "${ANDROID_HOME:-}" ] && ls -d "$ANDROID_HOME"/cmake/*/bin >/dev/null 2>&1; then
    CMAKE="$(ls -d "$ANDROID_HOME"/cmake/*/bin | sort -V | tail -1)/cmake"
  fi
  GEN=()
  command -v ninja >/dev/null 2>&1 && GEN=(-G Ninja)
  [ -x "$(dirname "$CMAKE")/ninja" ] && GEN=(-G Ninja -DCMAKE_MAKE_PROGRAM="$(dirname "$CMAKE")/ninja")
  "$CMAKE" -S native -B "$B" "${GEN[@]}" -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_static
  "$CMAKE" --build "$B" -j"$(nproc 2>/dev/null || echo 2)"
  STRIP="$(ls "$NDK"/toolchains/llvm/prebuilt/*/bin/llvm-strip | head -1)"
  mkdir -p "$STAGE/zygisk" "$STAGE/lib/arm64-v8a"
  cp "$B/libmicmask_loader.so" "$STAGE/zygisk/arm64-v8a.so"
  cp "$B/libmicmask_zyg.so" "$B/libshadowhook_nothing.so" "$STAGE/lib/arm64-v8a/"
  "$STRIP" --strip-unneeded "$STAGE/zygisk/arm64-v8a.so" "$STAGE/lib/arm64-v8a/libmicmask_zyg.so"
  # 源码随模块分发（GPL）：不含 third_party（由 prepare_deps.py 固定 sha256 下载）
  mkdir -p "$STAGE/native"
  cp native/*.cpp native/*.h native/CMakeLists.txt native/prepare_deps.py native/deps.lock.json "$STAGE/native/"
  ls -l "$STAGE/zygisk" "$STAGE/lib/arm64-v8a"
elif [ "${MM_REQUIRE_ZYGISK:-0}" = "1" ]; then
  echo "::error::没有 NDK，无法编译进程内供音（Zygisk）部分" >&2
  exit 1
else
  echo "警告：没有 NDK，只打包系统权限部分（不含进程内供音）" >&2
fi

cd "$STAGE"
find . -name '*.sh' -exec chmod 0755 {} +
zip -r -X "$OUT" . -x '*.apk' >/dev/null
echo "已生成 $OUT"
unzip -l "$OUT"
