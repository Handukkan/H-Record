<p align="center">
  <img src="logo/file_00000000f04882119564c0468d94a3b7.png" width="160" alt="H-Record logo">
</p>

<div align="center">

# H-Record

**Root screen recorder with raw internal audio and constant-frame-rate video.**

![Android](https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white)
![Root](https://img.shields.io/badge/requires-root-red)
![Kotlin](https://img.shields.io/badge/Kotlin-1.9-7F52FF?logo=kotlin&logoColor=white)
![Version](https://img.shields.io/badge/version-0.2.0-blue)
![License](https://img.shields.io/badge/license-MIT-green)

<!-- Replace with your own banner or screenshot -->
<!-- <img src="docs/images/banner.png" width="720" alt="H-Record banner"> -->

</div>

---

## Why H-Record?

Many stock screen recorders encode with **VBR** and **VFR**, and capture audio *after* the system's sound enhancement (for example DTS). The result is a recording that stutters in editors, drifts out of sync, and is far louder than what you heard.

H-Record avoids both problems by running its own root daemon:

| Problem with stock recorders | What H-Record does |
|---|---|
| Variable frame rate | A fixed-clock render loop submits exactly one frame per tick, so output is **CFR** |
| Variable bitrate, blocky motion | **CBR** HEVC encoding at a bitrate you choose (2 to 40 Mbps) |
| Audio boosted by system effects | Captures **REMOTE_SUBMIX** directly, before the effect chain, with **0 dB** gain by default |
| Speaker goes silent while recording | **Live monitor** plays the captured audio back to your speaker or headphones |
| Audio and video drift apart | Audio timestamps are anchored to the video clock, with an adjustable offset |

## Features

- **Constant frame rate:** 60 or 30 fps, driven by a fixed clock rather than the display's refresh timing
- **CBR HEVC video:** hardware encoder, no B-frames, real-time priority
- **Raw internal audio:** AAC-LC, 48 kHz stereo, 256 kbps, captured from the remote submix
- **Live audio monitor:** hear the game while recording, with its own volume and no effect on the recorded file
- **Audio sync offset:** adjustable from -2000 to +2000 ms
- **Optional recording gain:** -30 to +6 dB, with a peak meter and clip counter in the status text
- **Rotation aware:** follows screen rotation and resolution changes
- **Notification controls:** Record and Stop from the shade, so you never need to open the app mid-game
- **Material 3 UI** with dynamic color

<!-- Add your screenshots here, for example:
<p align="center">
  <img src="docs/images/main.png" width="260" alt="Main screen">
  <img src="docs/images/notification.png" width="260" alt="Notification controls">
  <img src="docs/images/settings.png" width="260" alt="Audio settings">
</p>
-->

## Requirements

- Android 10 or newer (`minSdk 29`)
- A rooted device (Magisk or KernelSU), with root granted to H-Record
- A hardware HEVC encoder

> **Note:** H-Record uses hidden Android APIs (`SurfaceControl` display mirroring and `AudioManager` device listing) through reflection. The screen mirroring code was written against Android 12. Other versions may behave differently, since these APIs are not part of the public SDK.

## Installation

1. Download the APK from the [Releases](../../releases) page, or build it yourself (see [Building](#building)).
2. Install it and open H-Record.
3. Tap **Start**. When Magisk or KernelSU asks, **grant root**.
4. Allow notifications if you want the Record and Stop controls.

## Usage

1. Choose your resolution, frame rate, rotation and bitrate.
2. Tap **Start** in the app, or **Record** in the notification.
3. Play your game or app.
4. Tap **Stop** to finalize the file.

Recordings are saved to:

```
/storage/emulated/0/Movies/H-Record/H-Record_<yyyyMMdd_HHmmss>.mp4
```

## Settings

| Setting | Range | Default | Notes |
|---|---|---|---|
| Resolution | 720×1632, 576×1312, 480×1088, Custom | 720×1632 | Lower values reduce GPU load while gaming |
| Frame rate | 60 fps, 30 fps, Custom | 60 | Pick one that divides your display refresh rate |
| Rotation | Auto, Portrait, Landscape | Auto | Fixed when recording starts |
| Bitrate | 2 to 40 Mbps (CBR) | 16 Mbps | |
| Recording gain | -30 to +6 dB | 0 dB | Leave at 0 dB for raw audio |
| Audio sync offset | -2000 to +2000 ms | +15 ms | Positive means audio plays later |
| Live monitor | on or off | on | Does not affect the recording |
| Monitor volume | -30 to 0 dB | 0 dB | Also follows your media volume keys |

## How it works

```
                        ┌──────────────────────────────────────────┐
                        │            Root daemon (app_process)     │
                        │                                          │
  Display ──mirror──►   │  SurfaceControl ─► OES texture ─►        │
  (SurfaceFlinger)      │  fixed-clock GL loop ─► HEVC CBR ─┐      │
                        │                                   ├─► MP4│
  Audio mix ─submix─►   │  AudioRecord ─► AAC-LC 256k ──────┘      │
                        │        │                                 │
                        │        └─► Live monitor ─► Speaker /     │
                        │            (separate volume)  Headphones │
                        └──────────────────────────────────────────┘
```

- **Video:** the display is mirrored through a virtual `SurfaceControl` display into a texture. A loop ticking every `1/fps` seconds draws one frame per tick and stamps it with an exact presentation time. If the loop ever falls behind, it skips forward on the time grid instead of bursting frames.
- **Audio:** `REMOTE_SUBMIX` is read as float PCM and encoded to AAC. Each sample's timestamp is derived from the video clock plus your offset.
- **Monitor:** the same raw samples are handed to a separate thread and played through an `AudioTrack` pinned to a physical output device. The monitor stays silent until it proves it is not feeding the submix, which would create an echo loop. It checks the reported route, then plays a brief, quiet 17.5 kHz probe tone and listens for it in the capture. These checks take about 3 seconds after recording starts and repeat when you plug or unplug headphones.
- **Daemon:** the recorder runs as a separate root process, so recording continues independently of the app UI. Logs are written to `/data/local/tmp/hrecord/daemon.log`.

## Tuning

### Audio arrives too early or too late

The audio path and video path have different latencies, and games vary. To calibrate:

1. Record a short clip containing an obvious sound and visual event together, such as a button tap.
2. Step through the video frame by frame and measure the gap between the visual and the sound.
3. Enter that gap as the **Audio sync offset**. Positive values delay the audio.

### Reducing dropped frames

- Watch the **slipped** counter in the status text. Above 0 means the recorder fell behind. At 0 with visible judder, the cause is usually frame cadence or the game itself.
- Choose a frame rate that divides your display refresh rate: 60 or 30 on 60 and 120 Hz screens, 45 or 30 on 90 Hz screens. Lock the game to the same rate if you can.
- Use a lower resolution such as 576×1312. Mirroring costs GPU time in SurfaceFlinger, and it scales with output size.
- Keep the H-Record window closed while recording. The app polls root while it is visible.
- Disable battery saver and watch device temperature.

## Troubleshooting

| Symptom | What to check |
|---|---|
| "Root access was not granted" | Allow H-Record in Magisk or KernelSU, then retry |
| Daemon fails to start | Open `/data/local/tmp/hrecord/daemon.log` and `daemon.out` |
| File has no audio | Look for `audio unavailable` or `audio watchdog` in `daemon.log` |
| Speaker silent while recording | Make sure **Live monitor** is on. Check `daemon.log` for lines starting with `monitor:` |
| Monitor stays off | Check `daemon.log` for `monitor:` lines. `LOOP DETECTED` or `routed into REMOTE_SUBMIX` means your device sends the monitor into the recording, so it is disabled to keep the file clean |
| Audio out of sync | See [Audio arrives too early or too late](#audio-arrives-too-early-or-too-late) |

## Building

Requirements: JDK 17 and Gradle 8.9.

```bash
gradle wrapper --gradle-version 8.9
./gradlew assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

A GitHub Actions workflow (`Build APK`) is included and can be started manually from the **Actions** tab. It uploads the debug APK as an artifact.

## Project structure

```
app/src/main/java/com/hikkiv/hrecorder/
├── MainActivity.kt        Settings UI
├── ControlService.kt      Record / Stop notification
├── DaemonController.kt    Starts, stops and queries the root daemon
├── RecorderDaemon.kt      Daemon entry point and main loop
├── VideoEngine.kt         SurfaceControl mirror, GL loop, HEVC CBR encoder
├── AudioEngine.kt         Submix capture, gain, AAC encoder, A/V timing
├── MonitorOutput.kt       Live monitor playback
├── MuxerSink.kt           Thread-safe MP4 muxer wrapper
├── SurfaceControlApi.kt   Reflection wrapper for hidden display APIs
├── RootShell.kt           su helper
├── RecoderConfig.kt       Recording configuration
└── Prefs.kt               Saved settings
```

## Disclaimer

H-Record relies on root access and non-public Android APIs. Use it at your own risk. Behavior may differ between devices and Android versions, and some games or apps may block screen capture.

## License

Released under the [MIT License](LICENSE).

---

<div align="center">

Made by **HikkiV 2nd**

</div>
