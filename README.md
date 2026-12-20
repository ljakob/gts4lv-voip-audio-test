# VoIP Audio Test

A minimal Android app that exercises the voice-communication audio paths
(playback via `AudioTrack`, capture via `AudioRecord`) with nothing else in
the way: no network, no codec, no audio processing. It was written to
reproduce a "no audio in VoIP calls" problem on the Samsung Galaxy Tab S5e LTE
(SM-T725, `gts4lv`) running LineageOS 22.2, but it is not device specific.

Everything the app does is logged under the logcat tag `VoipAudioTest`, so the
app's view and the audio HAL's view can be read side by side.

## What it does

One screen, a few switches:

| Switch | Values |
|---|---|
| Audio mode | `MODE_NORMAL` / `MODE_IN_COMMUNICATION` |
| Output | built-in speaker / Bluetooth SCO (`setCommunicationDevice`) |
| Playback usage | `USAGE_MEDIA` / `USAGE_VOICE_COMMUNICATION` |
| Capture source | `MIC` / `VOICE_COMMUNICATION` |
| Sample rate | 16000 / 48000 Hz, mono, 16-bit PCM |

Buttons: **Tone** (1 kHz sine at -6 dBFS), **Mic** (capture with level
meter), **Tone+Mic** (both, like a call), **Loopback** (mic to output), **Stop**.

Permissions: `RECORD_AUDIO`, `MODIFY_AUDIO_SETTINGS`, `BLUETOOTH_CONNECT`.
No network permission.

## Build

Requires JDK 17 or 21 and an Android SDK with platform 34 and build-tools 34.0.0.

```sh
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Drive it from adb

The activity accepts intent extras, so a test run needs no tapping:

```sh
adb shell am start -n audiotest.voip.gts4lv/.MainActivity \
    --es mode comm --es out speaker --es usage voice --es source voice \
    --ei rate 16000 --es action play --ei secs 5
```

| Extra | Type | Values |
|---|---|---|
| `mode` | string | `normal`, `comm` |
| `out` | string | `speaker`, `bt` |
| `usage` | string | `media`, `voice` |
| `source` | string | `mic`, `voice` |
| `rate` | int | `16000`, `48000` |
| `action` | string | `play`, `record`, `call`, `loopback`, `apply`, `stop` |
| `secs` | int | stop automatically after this many seconds |
| `label` | string | shown in large type on screen (case number) |
| `playrate` | int | playback rate if it should differ from `rate` |
| `recfirst` | boolean | in `call`, start capture 0.5 s before playback |
| `retries` | int | retry creating the `AudioTrack` this many times |
| `lowlat` | boolean | request `PERFORMANCE_MODE_LOW_LATENCY` |

`scripts/run_case.sh` runs one case and saves the matching logcat lines
(app, `audio_hw_primary`, AudioFlinger, audio policy) to `runs/<label>.log`.

## Findings on SM-T725 (gts4lv), LineageOS 22.2

See [BUG_REPORT.md](BUG_REPORT.md) for the device details, the result table
and log excerpts. Short version:

- `MODE_IN_COMMUNICATION` + `USAGE_VOICE_COMMUNICATION` + 16 kHz mono: the
  `AudioTrack` cannot be created. The HAL opens the `voip_rx` output
  (`DIRECT|VOIP_RX`, usecase `voip-call`), puts it into standby at once, and
  AudioFlinger rejects the track. Apps that play call audio at 16 kHz are silent.
- The same at 48 kHz is audible, because the HAL refuses the `voip_rx` output
  and the track falls back to the primary output.
- Capture works in `MODE_IN_COMMUNICATION`. In `MODE_NORMAL`, source
  `VOICE_COMMUNICATION` returns only zeros.

## License

Public domain, see [LICENSE](LICENSE) (Unlicense).
