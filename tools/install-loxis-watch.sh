#!/usr/bin/env bash
set -euo pipefail
# No discovery or device auto-selection. Pair using the system Wireless Debugging UI first.
if [[ $# != 2 ]]; then echo "Usage: $0 HOST:PORT signed-Loxis.apk" >&2; exit 2; fi
device=$1
apk=$2
adb=${ADB:-adb}
if ! [[ $device =~ ^([A-Za-z0-9][A-Za-z0-9.-]*|\[[a-fA-F0-9:]+\]):([0-9]{1,5})$ ]]; then echo 'Invalid watch address.' >&2; exit 2; fi
port=${BASH_REMATCH[2]}
if (( 10#$port < 1 || 10#$port > 65535 )); then echo 'Invalid connection port.' >&2; exit 2; fi
[[ -f $apk && $apk == *.apk ]] || { echo 'Specify a signed .apk.' >&2; exit 2; }
# Convert to absolute path so an input filename cannot become an adb option.
apk="$(cd -- "$(dirname -- "$apk")" && pwd)/$(basename -- "$apk")"
"$adb" connect "$device"
[[ $("$adb" -s "$device" get-state | tr -d '\r') == device ]] || { echo 'Watch not connected or authorized.' >&2; exit 1; }
features=$("$adb" -s "$device" shell pm list features | tr -d '\r')
grep -qx 'feature:android\.hardware\.type\.watch' <<< "$features" || { echo 'Selected device is not a watch.' >&2; exit 1; }
"$adb" -s "$device" install -r "$apk"
echo 'Installed. Open Loxis > Loxis Health to opt in. Battery and permissions were not changed.'
