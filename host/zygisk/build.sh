#!/usr/bin/env bash
# Build the module's Zygisk library for both Android ABIs and the guard dex it loads into system_server.
# Output: out/zygisk/arm64-v8a.so, out/zygisk/armeabi-v7a.so and out/hermessim-guard.dex.
set -eu
cd "$(dirname "$0")"

if [ -n "${ANDROID_NDK_HOME:-}" ]; then
  NDK="$ANDROID_NDK_HOME"
else
  NDK=""
  for base in "$HOME/Library/Android/sdk/ndk" /opt/homebrew/share/android-commandlinetools/ndk; do
    [ -d "$base" ] || continue
    NDK="$(ls -d "$base"/* | sort -V | tail -1)"
  done
fi
[ -n "$NDK" ] || { echo "Android NDK not found: set ANDROID_NDK_HOME" >&2; exit 1; }
TOOLCHAIN="$(ls -d "$NDK"/toolchains/llvm/prebuilt/* | head -1)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
D8="$(ls "$SDK"/build-tools/*/d8 2>/dev/null | sort -V | tail -1)"
ANDROID_JAR="$(ls "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -1)"
[ -x "$D8" ] || { echo "d8 not found under $SDK/build-tools: set ANDROID_HOME" >&2; exit 1; }
[ -f "$ANDROID_JAR" ] || { echo "android.jar not found under $SDK/platforms: set ANDROID_HOME" >&2; exit 1; }

# minSdk of the host app (Android 11)
API=30
mkdir -p out/zygisk
for pair in "aarch64-linux-android:arm64-v8a" "armv7a-linux-androideabi:armeabi-v7a"; do
  target="${pair%%:*}"
  abi="${pair##*:}"
  so="out/zygisk/$abi.so"
  # libc++ linked in statically: the Zygisk header's static locals need its guard functions, and the library must not
  # depend on a libc++_shared.so that system_server does not have.
  "$TOOLCHAIN/bin/clang++" --target="$target$API" -std=c++17 -O2 -fPIC -shared \
    -fno-exceptions -fno-rtti -fvisibility=hidden -fvisibility-inlines-hidden -ffunction-sections -fdata-sections \
    -Wall -Wextra -Werror -static-libstdc++ \
    -Wl,-z,max-page-size=16384 -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-s \
    -o "$so" jni/guard.cpp -llog
  "$TOOLCHAIN/bin/llvm-nm" -D --defined-only "$so" | grep -q ' T zygisk_module_entry$' \
    || { echo "$so does not export zygisk_module_entry" >&2; exit 1; }
  for a in $("$TOOLCHAIN/bin/llvm-readelf" -lW "$so" | awk '$1 == "LOAD" { print $NF }'); do
    [ $((a)) -ge 16384 ] || { echo "$so: a segment is aligned to $a, below 16 KB" >&2; exit 1; }
  done
  echo "built $so"
done

(cd ../android && ./gradlew -q :guard:jar)
DEXDIR="$(mktemp -d)"
trap 'rm -rf "$DEXDIR"' EXIT
"$D8" --release --min-api "$API" --lib "$ANDROID_JAR" --output "$DEXDIR" ../android/guard/build/libs/guard.jar
mv -f "$DEXDIR/classes.dex" out/hermessim-guard.dex
echo "built out/hermessim-guard.dex"
