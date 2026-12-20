# gts4lv: no call audio at 16 kHz, VoIP output stream (`voip_rx`) fails to start

Test results from 2026-12-20 with the app in this repository.

## Device

| | |
|---|---|
| Device | Samsung Galaxy Tab S5e LTE, SM-T725 (`gts4lv`) |
| LineageOS | 22.2, official nightly `lineage-22.2-20261218-nightly-gts4lv` |
| Build | `lineage_gts4lv-userdebug 15 BP1A.250505.005 340976ba73` |
| Kernel | `4.9.337-ga30605a54f3b` |
| Firmware / baseband | `T725XXS3DWA1` |
| Modifications | Magisk 31.1 (root), MindTheGapps. `/vendor` is the unmodified read-only partition; no Magisk overlay on `/vendor` or on any audio configuration. Root was not used for the tests. |

## Expected behavior

An app in `MODE_IN_COMMUNICATION` can play audio with
`USAGE_VOICE_COMMUNICATION` at 16 kHz mono, the usual format of VoIP apps.

## Current behavior

The `AudioTrack` cannot be created at all
(`UnsupportedOperationException: Cannot create AudioTrack`). VoIP apps that
open their player at 16 kHz get no player and stay silent, on speaker and on
Bluetooth. Observed with Groundwire 5.7.7 (OpenSL ES: `cannot realize player:
unsupported content`); media playback is fine.

Reported upstream: https://github.com/LineageOS/issues/issues/1414

The audio policy routes the track to the `voip_rx` mix port
(`AUDIO_OUTPUT_FLAG_DIRECT|AUDIO_OUTPUT_FLAG_VOIP_RX`, declared in
`/vendor/etc/audio_policy_configuration.xml` for 8000, 16000, 32000 and
48000 Hz). The HAL accepts the stream as usecase `voip-call`, puts it into
standby immediately, AudioFlinger fails to read its latency and rejects the
track, and closing the stream fails:

```
I/AudioFlinger: openOutput() ... Device AUDIO_DEVICE_OUT_SPEAKER, SamplingRate 16000, Format 0x000001, Channels 0x1, flags 0x8001
D/audio_hw_primary: adev_open_output_stream: enter: format(0x1) sample_rate(16000) channel_mask(0x1) devices(0x2) flags(0x8001)
D/audio_hw_primary: adev_open_output_stream: Stream (0xefc4eb00) picks up usecase (voip-call)
D/audio_hw_primary: out_standby: enter: stream (0xefc4eb00) usecase(44: voip-call)
E/AudioFlinger: Error when retrieving output stream latency
E/AudioTrack: createTrack_l(0): AudioFlinger could not create track, status: -2147483648 output 0
I/VoipAudioTest: ERROR building AudioTrack: java.lang.UnsupportedOperationException: Cannot create AudioTrack
E/audio_hw_primary: adev_close_output_stream: Compress voip output cannot be closed, error:-22
```

At 48 kHz the HAL refuses the same output, the track falls back to the
primary output and is audible:

```
I/AudioFlinger: openOutput() ... SamplingRate 48000, Format 0x000001, Channels 0x1, flags 0x8001
D/audio_hw_primary: adev_open_output_stream: deepbuffer_as_primary property is set to 1
E/audio_hw_primary: adev_open_output_stream: Primary output is already opened
D/audio_hw_primary: adev_open_output_stream: exit: ret -17
D/audio_hw_primary: start_output_stream: enter: stream(0xefc464c0)usecase(2: low-latency-playback) devices(0x2)
```

## Steps to reproduce

1. Build and install the app (see [README.md](README.md)).
2. Run:
   ```sh
   adb shell am start -n audiotest.voip.gts4lv/.MainActivity \
       --es mode comm --es out speaker --es usage voice --ei rate 16000 \
       --es action play --ei secs 5
   ```
   or select `IN_COMMUNICATION`, `Speaker`, `VOICE_COMMUNICATION`, `16000` and tap **Tone**.
3. No tone; logcat shows the lines above. Repeat with `--ei rate 48000`: tone is audible.

## Results

Playback, built-in speaker, 1 kHz tone, judged by ear:

| Case | Mode | Usage | Rate | Result |
|---|---|---|---|---|
| P1 | NORMAL | MEDIA | 16000 | audible |
| P2 | NORMAL | MEDIA | 48000 | audible |
| P3 | NORMAL | VOICE_COMMUNICATION | 16000 | audible |
| P4 | NORMAL | VOICE_COMMUNICATION | 48000 | audible |
| P5 | IN_COMMUNICATION | MEDIA | 16000 | audible |
| P6 | IN_COMMUNICATION | MEDIA | 48000 | audible |
| **P7** | **IN_COMMUNICATION** | **VOICE_COMMUNICATION** | **16000** | **silent, track rejected** |
| P8 | IN_COMMUNICATION | VOICE_COMMUNICATION | 48000 | audible (fallback to primary output) |

Capture, built-in microphone, level measured by the app (ambient speech in the room):

| Case | Mode | Source | Rate | Result |
|---|---|---|---|---|
| M1 | NORMAL | MIC | 16000 | signal (low level, about -65 dBFS) |
| M2 | NORMAL | MIC | 48000 | signal |
| **M3** | **NORMAL** | **VOICE_COMMUNICATION** | **16000** | **zeros only** |
| **M4** | **NORMAL** | **VOICE_COMMUNICATION** | **48000** | **zeros only** |
| M5 | IN_COMMUNICATION | MIC | 16000 | signal |
| M6 | IN_COMMUNICATION | MIC | 48000 | signal |
| M7 | IN_COMMUNICATION | VOICE_COMMUNICATION | 16000 | signal |
| M8 | IN_COMMUNICATION | VOICE_COMMUNICATION | 48000 | signal |

In M3/M4 the input stream (usecase `audio-record-voip`) never starts:
`start_input_stream: exit: status(-1)` repeats about ten times per second.

Call scenario, tone and capture at the same time, `IN_COMMUNICATION`,
usage and source `VOICE_COMMUNICATION`, speaker:

| Case | Variant | Playback | Capture |
|---|---|---|---|
| C1 | 48000 | audible | signal |
| C2 | 16000 | silent, track rejected | signal |
| C3 | 48000, low latency requested | audible | signal |
| C4 | 48000, capture started first | audible | signal |
| C5 | 16000, track creation retried 3 times | silent, rejected every time | signal |
| C6 | capture 16000, playback 48000 | audible | signal |

Not tested yet: Bluetooth SCO output.

## Logs

Filtered logcat (app, `audio_hw_primary`, AudioFlinger, audio policy) of
four cases is in [`logs/`](logs/): P7 and C2 (failure), P8 (fallback), M3 (zeros).
