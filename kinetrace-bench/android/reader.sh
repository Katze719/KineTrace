#!/usr/bin/env bash
# Synthetic producer only, no camera. Use the same NDK build as bench.sh.
set -euo pipefail
: "${ANDROID_SERIAL:?set ANDROID_SERIAL to the test device}"
: "${ANDROID_HOME:?set ANDROID_HOME to the SDK root}"
export PATH="$ANDROID_HOME/platform-tools:$PATH"
cd "$(dirname "$0")/../.."
ndk=${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/27.2.12479018}
dir=target/ndk-after
cmake -G Ninja -B "$dir" -S kinetrace-bench/android -DREFERENCE=OFF \
  -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DCMAKE_BUILD_TYPE=Release >&2
cmake --build "$dir" --target reader_latency >&2
remote=$(adb shell 'mktemp -d /data/local/tmp/kinetrace.XXXXXX' | tr -d '\r')
[[ "$remote" =~ ^/data/local/tmp/kinetrace\.[[:alnum:]]+$ ]]
trap 'adb shell "cd $remote && rm reader_latency && cd .. && rmdir $remote"' EXIT
adb push "$dir/reader_latency" "$remote/reader_latency" >&2
adb shell -T "cd $remote && chmod 700 reader_latency && ./reader_latency"
