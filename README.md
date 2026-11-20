# fitcast

Mirror an Android phone to an Android TV over local Wi-Fi. The phone crops the image so
landscape video fills the TV with no black bars.

| Module      | What it is                                             | minSdk |
|-------------|--------------------------------------------------------|--------|
| `:protocol` | Pure Kotlin/JVM: packet framing, messages, handshake   | n/a    |
| `:sender`   | Phone app (Jetpack Compose)                            | 29     |
| `:receiver` | Android TV app (plain Views, Leanback launcher)        | 24     |

Toolchain: Gradle 8.14.3 (wrapper included), Android Gradle Plugin 8.11.1, Kotlin 2.2.0,
compileSdk/targetSdk 36, JDK 21 to run Gradle. Versions are in `gradle/libs.versions.toml`.

## Build and install (Windows, Android Studio Terminal / PowerShell)

```
.\gradlew.bat :protocol:test :sender:testDebugUnitTest :receiver:testDebugUnitTest
.\gradlew.bat assembleDebug
adb install -r sender\build\outputs\apk\debug\sender-debug.apk
adb -s <tv-id-from-adb-devices> install -r receiver\build\outputs\apk\debug\receiver-debug.apk
```

`-r` replaces the Milestone 1 build already on the devices.

## Using it

1. On the TV, open **FitCast Receiver**. It shows the TV name, its `IP:port` and a 4-digit pairing code.
2. On the phone, open **FitCast**. The TV appears under "TVs on your Wi-Fi". If it doesn't, tap
   **Enter IP address** and type the address shown on the TV.
3. Tap **Mirror** and enter the pairing code (needed only the first time per TV), allow
   notifications and audio if asked, then accept Android's screen-sharing prompt.
   - On Android 14+ you can pick **"A single app"** in that prompt.
4. Play a video. With **Auto** (the default) FitCast finds the area where the video is playing,
   in landscape or portrait, and sends exactly that area, so it fills the TV.
5. On the TV remote, **OK / Menu / Info** shows or hides the stats overlay. Press **Back twice** to stop
   (the first press shows "Press Back again to stop casting").
   On the phone, use **Stop** in the app or in the notification. The notification can also cycle crop modes.

## How it works (one paragraph per stage)

- **Capture.** MediaProjection runs in a foreground service. On Android 14+ the service is promoted
  to the foreground *before* `getMediaProjection()` is called.
- **Crop.** VirtualDisplay → SurfaceTexture → one OpenGL ES 2.0 quad drawn into the encoder's input Surface.
  Its texture coordinates span only the crop rectangle, so cropping and scaling cost one GPU draw and no pixel copies.
  The encoder always outputs the TV's aspect ratio (e.g. 1920×1080 for a 16:9 TV). Anything that doesn't match
  is letterboxed with black inside the frame, so rotation and crop changes never restart the encoder.
- **AUTO crop (default).** Four times a second the GPU draws the screen into a ~256 px wide buffer.
  `VideoRegionDetector` then finds the large rectangle where pixels keep changing, i.e. the playing video;
  static UI, black bars and side panels don't move. The edges are snapped to the exact border and trimmed by 0.4%.
  An area only counts as video if most of it changes (a loading spinner only changes along its ring), it's
  at least 30% of the screen in landscape, and in portrait only a full-width, landscape-shaped player
  counts. Animated ads, icons, scrolling feeds and vertical full-screen videos are left uncropped.
  The crop never jumps. The first fit needs ~3 s of samples plus 1.5 s of agreement. After that, a bigger
  area is accepted after 2 s, but the crop only shrinks or moves if every strip it would drop has been
  black for ~10 s (a real letterbox/pillarbox bar). Still or dark parts of the video, fading controls and
  subtitles can't zoom the picture in. Rotating the phone or tapping **Refit video** (in the app or the
  notification) starts a fresh fit. That area is sent to the TV,
  scaled to fit (it fills a 16:9 TV when the video is 16:9). A paused video keeps its crop; after 30 s with
  no motion the full screen is shown. MATCH_TV and the 16:9 / 21:9 / 4:3 presets are simple centre crops.
- **Encode.** H.264 via MediaCodec. Encoders are probed with MediaCodecList, hardware first.
  - Every rung of the ladder (1080p60 → 1080p30 → 720p60 → 720p30 → 540p30) is tried per encoder,
    first trusting the capability tables, then ignoring them.
  - Sizes are aligned to 8 px, retried at 16. The working config is remembered per OS build.
  - Low-latency settings: no B-frames, KEY_LATENCY=1, realtime priority, a 2 s GOP,
    and the previous frame is repeated on a static screen.
- **Audio.** AudioPlaybackCapture (media, game and unknown usages), 48 kHz stereo (44.1 kHz fallback),
  encoded to AAC-LC at 128 kbps. If permission is denied or capture fails, FitCast mirrors video only.
- **Discovery.** UDP broadcast (port 47801) plus NSD/mDNS, merged; manual IP entry as a last resort.
- **Network.** One TCP connection with TCP_NODELAY, using the binary framing in `:protocol`.
  - The sender queues frames instead of blocking the encoder. Queue age drives adaptive bitrate:
    8 → 6 → 4 → 2.5 Mbps, then a lower resolution, and back up after 10 s of stability.
  - Past 500 ms of backlog, queued video is dropped and a keyframe is requested.
  - Pings run once a second. 6 s of silence counts as a lost link, and the phone then retries for 60 s.
- **TV.** The decoder renders straight to a SurfaceView, using KEY_LOW_LATENCY where supported.
  - Audio is the master clock: a frame is shown when PTS ≤ audio clock + 20 ms and dropped when it is >100 ms late.
    Without audio, frames are shown as soon as they are decoded.
  - The jitter buffer is ~150 ms (~400 ms while waiting on audio). On overflow it skips to the newest keyframe.
  - One phone at a time; a second one is told "busy".
  - Pairing: a correct code earns a 128-bit token the phone stores, so later connections skip the code.

## Milestone notes

### Milestone 1: skeleton and protocol ✅ (tested on your devices)

### Milestone 2: device compatibility layer
**Built:**
- `DisplayMetricsReader`: WindowMetrics on API 30+ with a DisplayMetrics fallback, plus cutout insets and a
  display listener for rotation, resolution changes and folding.
- `EncoderProbe`: lists encoders with sizes, alignment, bitrate range, VBR/CBR support and max fps at 1080p/720p.
- `QualityLadder`, `EncoderMemory`.
- The **Diagnostics** screen, with **Copy diagnostics**: device, SoC, display, every encoder, the remembered
  config, settings and the last 150 log lines.

**Test:** open FitCast → **Diagnostics**. Check that the display size matches your phone, the rotation updates
after you rotate and tap Refresh, and at least one `[HW]` encoder is listed. Copy the diagnostics from each test
phone and keep them; they're what to send when something fails.

### Milestone 3: capture → GL crop → H.264 → MP4
**Built:** `MirrorService`, `GlCropRenderer`/`EglCore`, `VideoEncoder` with the fallback ladder, and `Mp4Recorder`.

**Test:** **Record test clip** → accept the prompt → within 15 s open YouTube in landscape and play a video.
Then tap **Play last clip** (it's also in Gallery under Movies/FitCast). The video should fill the 16:9 clip with no
side bars. Repeat in portrait (full screen, letterboxed) and with each crop mode.

### Milestone 4: receiver and video streaming
**Built:**
- The TV idle screen: name, IP:port, pairing code, and "Forget paired phones".
- `ReceiverServer`: NSD advertising and busy rejection. `ReceiverSession`: handshake and pairing.
- `DecoderCaps`, which tells the phone the TV's decode limits. `VideoPipeline`, which reconfigures the decoder mid-stream.
- On the phone: NSD discovery with a multicast lock, manual IP entry, trusted receivers, and `StreamConnection`/`SendQueue`.

**Test:** mirror to the TV, play landscape video, and press OK on the remote for the overlay. Check:
- Latency should be roughly 100–300 ms.
- Rotate the phone, switch crop modes from the app or the notification, and stop from both sides.
- Try a wrong pairing code, a second phone while one is connected, and manual IP entry.

### Milestone 5: audio and A/V sync
**Built:** `AudioCaptureEncoder` on the phone; `AudioPipeline` with its audio clock and `AvSync` on the TV.

**Test:** play a video with clear speech and check lip sync. Deny the audio permission and confirm video still works.
Netflix-type apps give silence and a black screen by design.

### Milestone 6: AUTO crop, presets, rotation/foldables, adaptive quality, overlay, reconnection, OEM help
**Built:**
- AUTO detection with stability and animation, the 16:9 / 21:9 / 4:3 / None presets, and Android 14
  single-app resize and visibility handling.
- `AdaptiveBitrate`, reconnection, the "Keep FitCast running" screen (battery exemption and
  manufacturer-specific steps), and a notification if Android killed FitCast mid-session.

**Test:**
- AUTO with a 21:9 movie trailer: the top/bottom bars should disappear about 4 s after they appear.
- Walk away from the router to watch the bitrate drop in the stats, then come back.
- Turn TV Wi-Fi off for 10 s: the phone shows "Reconnecting…" and resumes.

## Test checklist (all milestones)

| Area | Devices / conditions |
|---|---|
| Aspect ratios | ~19.5:9 (e.g. Pixel/Samsung S), 20:9 (Redmi/Tecno), 21:9 (Xperia) if available, a tablet, a foldable |
| Android versions | 10, 12, 14+ (14+: try "single app" sharing and hide/show that app) |
| Performance | one low-end phone and one mid/high-end phone |
| TV side | one Android TV box (Android 7–9, 1–2 GB RAM) and one Google TV device |
| Network | 2.4 GHz and 5 GHz Wi-Fi; manual IP entry when NSD finds nothing |
| Each case | crop modes, rotation, AUTO with 16:9 and 21:9 content, audio sync, stop from phone/TV/notification, reconnect |

Logcat filters: `FitCast/` (phone) and `FitCastRx/` (TV). Turn on **Verbose frame logging** in Diagnostics only
when chasing a per-frame problem.

## Known limitations

- **Protected apps.** DRM / FLAG_SECURE apps show black and their audio is silent. This is by design and is never bypassed.
- **Power button.** Pressing it locks the phone, and Android stops screen capture for every app.
  While casting, the phone stays on (dimmed) instead of timing out.
- **Sound on the TV only.** The phone's media volume is muted while casting and restored afterwards.
  On the rare phone where muting also silences the capture, fitcast detects it and unmutes, so sound
  plays on both. Pressing the phone's volume keys during casting unmutes the phone.
- **H.264 only.** HEVC is reported in HELLO for later use but isn't negotiated yet.
- **Background restrictions.** Some OEM firmwares still kill foreground services; follow the "Keep FitCast running" steps.
- **One TV app session.** If the TV app goes to the background (Home button), the stream stops and the phone
  shows "TV ended the session".
- **Latency estimate.** The TV overlay latency is an estimate (RTT/2 + buffer + decode). The two devices'
  clocks aren't synchronised.
- **Single-app sharing.** In Android 14+ single-app mode, the AUTO safe-area exclusion uses the app window
  rather than the screen cutout.
