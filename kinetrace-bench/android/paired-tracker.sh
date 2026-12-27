#!/usr/bin/env bash
# Compare two revisions in one process on the same generated input.
set -euo pipefail
: "${ANDROID_SERIAL:?select the test device}"
: "${ANDROID_HOME:?set the Android SDK path}"
: "${1:?pass the baseline git revision}"
cd "$(dirname "$0")/../.."
ndk=${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/27.2.12479018}
export PATH="$ANDROID_HOME/platform-tools:$PATH"
compiler="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang++"
out=$(mktemp -d)
remote=$(adb shell 'mktemp /data/local/tmp/kt.XXXXXX' | tr -d '\r')
[[ "$remote" =~ ^/data/local/tmp/kt\.[[:alnum:]]+$ ]]
cleanup() {
    rm -f "$out"/{before.cpp,before.o,paired}
    rmdir "$out"
    adb shell rm -f "$remote"
}
trap cleanup EXIT
git show "$1:kinetrace-core/src/tracker.cpp" > "$out/before.cpp"
# Rename the original C API and the tracker type. The kernel API is shared.
flags=(-std=c++23 -O3 -Wall -Ikinetrace-core/include)
symbols=(-DKtTracker=BaseTracker)
while read -r name; do
    symbols+=("-D$name=base_$name")
done < <(grep -oE 'kt_[[:alnum:]_]+\(' kinetrace-core/include/kinetrace.h |
          tr -d '(' | grep -vE 'kt_resize|kt_difference')
"$compiler" "${flags[@]}" "${symbols[@]}" -c "$out/before.cpp" -o "$out/before.o"
"$compiler" "${flags[@]}" kinetrace-core/src/{tracker,image}.cpp \
  kinetrace-bench/android/paired-tracker.cpp "$out/before.o" -static-libstdc++ -o "$out/paired"
adb push "$out/paired" "$remote"
adb shell "chmod 700 $remote"
for i in 1 2 3; do adb shell "$remote"; done
