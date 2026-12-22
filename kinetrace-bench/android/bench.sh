#!/usr/bin/env bash
# Push only the benchmark binary and synthetic luma. No camera, microphone, or root.
set -euo pipefail
: "${ANDROID_SERIAL:?set ANDROID_SERIAL to the test device}"
: "${ANDROID_HOME:?set ANDROID_HOME to the SDK root}"
export PATH="$ANDROID_HOME/platform-tools:$PATH"
cd "$(dirname "$0")/../.."
out=${1:-demo/android}
mkdir -p "$out"
ndk=${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/27.2.12479018}
remote=$(adb shell 'mktemp -d /data/local/tmp/kinetrace.XXXXXX' | tr -d '\r')
[[ "$remote" =~ ^/data/local/tmp/kinetrace\.[[:alnum:]]+$ ]]
fixture=$(mktemp -d)
cleanup(){
    rm -f "$fixture"/{car.mp4,taps.json,truth.csv}
    rmdir "$fixture"
    adb shell "cd '$remote' && rm -f input.y before after && cd .. && rmdir '$remote'" || true
}
trap cleanup EXIT
python3 tests/fixture.py "$fixture"
ffmpeg -v error -nostdin -i "$fixture/car.mp4" -vf scale=640:360 -pix_fmt gray -f rawvideo -y "$out/input.y"
adb push "$out/input.y" "$remote/input.y"
for variant in before after; do
    ref=OFF
    if [[ "$variant" = before ]]; then ref=ON; fi
    dir=target/ndk-$variant
    cmake -G Ninja -B "$dir" -S kinetrace-bench/android -DREFERENCE="$ref" \
      -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
      -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DCMAKE_BUILD_TYPE=Release
    cmake --build "$dir"
    adb push "$dir/device_bench" "$remote/$variant"
done
adb shell "cd '$remote' && chmod 700 before after"
for pair in 'before 1' 'after 1' 'after 2' 'before 2' 'before 3' 'after 3'; do
    read -r variant run <<< "$pair"
    adb exec-out "$remote/$variant" "$remote/input.y" 3 > "$out/$variant-$run.csv"
done
for variant in before after; do
    adb shell -T "$remote/$variant --workload" > "$out/$variant-workload.csv"
done
python3 kinetrace-bench/android/compare.py "$out"
