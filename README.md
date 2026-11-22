# FitCast

Mirror an Android phone to an Android TV over local Wi-Fi, with no black bars.

Most screen mirroring sends the whole phone screen, so a landscape video ends up framed by bars on the TV. FitCast finds the area where the video is playing and sends only that, scaled to fill the TV.

## Features

- **Auto crop.** FitCast finds the playing video in landscape or portrait and fills the TV with it.
- **Manual presets.** You can choose Match TV, 16:9, 21:9, 4:3 or None.
- **TV only sound.** Audio is captured from the playing app and sent to the TV, and the phone is muted while casting.
- **Low latency.** H.264 hardware encoding goes over a single TCP connection, with audio as the master clock for A/V sync.
- **Adaptive quality.** Bitrate and resolution drop on a weak network and recover when it improves.
- **Simple pairing.** The first connection needs a 4-digit code shown on the TV. After that the phone reconnects without it.
- **Works on slow hardware.** The receiver runs on Android 7+ TV boxes with 1–2 GB of RAM.

## Project structure

| Module      | Description                                             | minSdk |
|-------------|---------------------------------------------------------|--------|
| `:protocol` | Pure Kotlin library: packet framing, messages, handshake | n/a    |
| `:sender`   | Phone app built with Jetpack Compose                     | 29     |
| `:receiver` | Android TV app built with plain Views and Leanback       | 24     |

## Requirements

- JDK 17 or newer to run Gradle
- Android SDK with platform 36
- A phone on Android 10 or newer and an Android TV (or TV box) on Android 7 or newer, both on the same network

The toolchain is Gradle 8.14.3 (the wrapper is included), Android Gradle Plugin 8.11.1 and Kotlin 2.2.0. All versions live in `gradle/libs.versions.toml`.

## Build

Open the project in Android Studio, or build from a terminal.

```bash
# Run the unit tests
./gradlew :protocol:test :sender:testDebugUnitTest :receiver:testDebugUnitTest

# Build debug APKs
./gradlew assembleDebug

# Install
adb install -r sender/build/outputs/apk/debug/sender-debug.apk
adb -s <tv-device-id> install -r receiver/build/outputs/apk/debug/receiver-debug.apk
```

On Windows, use `.\gradlew.bat` and backslashes in the paths.

## Usage

1. On the TV, open **FitCast Receiver**. It shows the TV name, its `IP:port` and a pairing code.
2. On the phone, open **FitCast**. The TV appears under **TVs on your Wi-Fi**. If it doesn't, tap **Enter IP address** and type the address shown on the TV.
3. Tap **Mirror**, enter the pairing code if you're asked for it, allow notifications and audio, and then accept Android's screen sharing prompt. On Android 14+ you can share **A single app**.
4. Play a video. With **Auto** crop, the video fills the TV.
5. On the TV remote, **OK**, **Menu** or **Info** toggles the stats overlay. Press **Back** twice to stop.
6. On the phone, stop from the app or the notification. The notification can also switch the crop mode and refit the video.

The **Record test clip** tool in the phone app saves a cropped MP4 to `Movies/FitCast`, so you can check the crop without a TV.

## How it works

**Capture.** MediaProjection runs in a foreground service. On Android 14+ the service enters the foreground before `getMediaProjection()` is called.

**Crop.** The VirtualDisplay feeds a SurfaceTexture, and one OpenGL ES 2.0 quad is drawn into the encoder's input surface. Its texture coordinates cover only the crop rectangle, so cropping and scaling take a single GPU draw with no pixel copies. The encoder always outputs the TV's aspect ratio (1920×1080 for a 16:9 TV). Anything that doesn't match is letterboxed inside the frame, so rotation and crop changes never restart the encoder.

**Auto crop.** Four times a second the GPU renders a small copy of the screen. `VideoRegionDetector` looks for the large rectangle whose pixels keep changing, which is the playing video. Static UI, black bars and side panels don't move, so they're left out.

- An area counts as video only if most of it changes. In landscape it must cover at least 30% of the screen. In portrait only a full-width, landscape-shaped player counts.
- Spinners, animated ads, scrolling feeds and full-screen vertical videos are left uncropped.
- The crop never jumps. The first fit takes about 3 s of samples plus 1.5 s of agreement. After that, a larger area is accepted after 2 s. The crop shrinks only when every strip it would drop has been black for about 10 s.
- A paused video keeps its crop. After 30 s with no motion, the full screen is shown again. Rotating the phone or tapping **Refit video** starts a fresh fit.

**Encode.** Video is H.264 through MediaCodec, hardware encoders first. Each encoder tries a quality ladder of 1080p60, 1080p30, 720p60, 720p30 and 540p30. The working configuration is remembered for each OS build. Low latency settings include no B-frames, realtime priority, a 2 s GOP, and repeating the last frame on a static screen.

**Audio.** AudioPlaybackCapture records at 48 kHz stereo (44.1 kHz as a fallback) and encodes to AAC-LC at 128 kbps. If permission is denied or capture fails, FitCast mirrors video only.

**Discovery.** FitCast uses UDP broadcast on port 47801 together with NSD/mDNS, and merges the results. You can enter an IP address manually as a fallback.

**Network.** Everything goes over one TCP connection with `TCP_NODELAY`, using the framing defined in `:protocol`.

- The sender queues frames instead of blocking the encoder. Queue age drives the adaptive bitrate, which steps through 8, 6, 4 and 2.5 Mbps and then a lower resolution. It goes back up after 10 s of stability.
- Past 500 ms of backlog, queued video is dropped and a keyframe is requested.
- Pings run once a second. After 6 s of silence the link counts as lost, and the phone retries for 60 s.

**TV.** The decoder renders straight to a SurfaceView, with low latency mode where it's supported.

- A frame is shown when its timestamp is within 20 ms of the audio clock. It's dropped when it's more than 100 ms late.
- The jitter buffer holds about 150 ms. On overflow it skips to the newest keyframe.
- One phone can connect at a time. A second phone is told the TV is busy.

## Known limitations

- **Protected content.** Apps that use DRM or `FLAG_SECURE` show black, and their audio is silent. This is by design and is never bypassed.
- **Power button.** Locking the phone stops screen capture. While casting, the screen stays on (dimmed) instead of timing out.
- **Volume keys.** Pressing the phone's volume keys while casting unmutes the phone.
- **H.264 only.** HEVC support is reported during the handshake but isn't negotiated yet.
- **Background restrictions.** Some manufacturers still kill foreground services. Follow the **Keep FitCast running** steps in the app.
- **TV app in the background.** Pressing Home on the TV ends the session.
- **Latency estimate.** The overlay latency is an estimate, because the two devices' clocks aren't synchronised.

## Contributing

Issues and pull requests are welcome. Run the unit tests before you submit a change.
