#!/usr/bin/env bash
set -euo pipefail
: "${ANDROID_SERIAL:?set ANDROID_SERIAL to an explicit test device}"
out=${1:?trace output path required}
remote=/data/misc/perfetto-traces/kinetrace-$$.pftrace
adb shell -T perfetto --txt -c - -o "$remote" < "$(dirname "$0")/record.pbtxt"
adb pull "$remote" "$out"
adb shell rm "$remote"
