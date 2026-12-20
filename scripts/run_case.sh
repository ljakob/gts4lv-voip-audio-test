#!/bin/sh
# Run one test case on the device and save the relevant logcat lines.
#
# Usage: scripts/run_case.sh <label> <mode> <out> <usage> <source> <rate> <action> <secs> [outdir]
#   mode   normal | comm
#   out    speaker | bt
#   usage  media | voice          (playback)
#   source mic | voice            (capture)
#   rate   16000 | 48000
#   action play | record | call | loopback
#
# Extra "am start" options can be passed in EXTRA, e.g. EXTRA="--ez lowlat true --ez recfirst true --ei retries 1 --ei playrate 48000".
#
# Select the device with ANDROID_SERIAL if more than one is connected.
# Writes <outdir>/<label>.log (default outdir: ./runs).
set -eu

[ $# -ge 8 ] || { sed -n '2,13p' "$0"; exit 2; }
label=$1 mode=$2 out=$3 usage=$4 source=$5 rate=$6 action=$7 secs=$8
outdir=${9:-runs}
pkg=audiotest.voip.gts4lv
mkdir -p "$outdir"

adb logcat -c
adb shell am start -n "$pkg/.MainActivity" \
    --es label "$label" --es mode "$mode" --es out "$out" --es usage "$usage" \
    --es source "$source" --ei rate "$rate" --es action "$action" --ei secs "$secs" ${EXTRA:-} >/dev/null
sleep $((secs + 2))
adb logcat -d -v time \
    | grep -E 'VoipAudioTest|audio_hw_primary|audio_hw_sec|audio_hw_|AudioFlinger|APM_AudioPolicyManager|AudioPolicyManager|msm8916_platform|msm8x16_platform|platform_info|audio_route|soundtrigger|ACDB|voice_extn|audio_extn' \
    > "$outdir/$label.log" || true
grep -E 'VoipAudioTest.*(routed=|mic rms|ERROR|WARNING|track end)' "$outdir/$label.log" | tail -4
