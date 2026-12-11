# AzTab — phone → Fire tablet "car display" over Bluetooth

## Install

**Tablet (Fire HD 8 / any Android 5.1+):** open this link in the tablet's browser (Silk), then open the
downloaded file and allow installs from the browser when asked:

**https://github.com/Aer0nic/aztab/releases/latest/download/AzTabDisplay.apk**

**Phone (Android 12+):** install `AzTabHost.apk` from the [latest release](https://github.com/Aer0nic/aztab/releases/latest),
open it, and grant Bluetooth, touch control (Accessibility) and music info (Notification access).
Sideloaded apps get Accessibility and Notification access greyed out at first: Settings › Apps › AzTab Host ›
⋮ › **Allow restricted settings**, then turn them on.
Later tablet updates are pushed from the phone over Bluetooth automatically.

**Optional but recommended — Shizuku:** lets apps run on their own tablet-sized
screen (independent of what the phone shows) and lets the phone's screen turn fully off while the tablet keeps going.
AzTab Host installs it with one tap ([thedjchi's Shizuku](https://github.com/thedjchi/Shizuku), bundled) and shows
the one-time wireless-debugging pairing steps. Then turn on **Start on boot** in Shizuku's settings (⚙): it restarts
itself after every reboot once the phone is on Wi-Fi.
- If another Shizuku build is installed (Play Store / official), AzTab offers to replace it; remove it from any other
  profile too (work profile, Island…), or Android refuses the new one.
- Some Android 17 builds report USB debugging as off to apps, which blocks Shizuku's own **Start** button. Start it
  once from a computer instead (Shizuku › Start by connecting to a computer › View command); after that it
  auto-starts on every reboot without one.

## Features
- **Independent tablet screen** (with Shizuku): Maps, Uber Driver, YouTube Music, etc. run on a virtual display
  sized for the tablet while the phone shows something else. Tablet keyboard (⌨) types into it.
- **Mirror toggle** (host app, "Show on the phone screen too"): the tablet mirrors the phone's own screen instead,
  so the app shows on both and can be controlled from either; follows phone rotation (Shizuku, no capture prompt).
- **Phone screen off while driving**: pressing power turns the phone's panel off but the tablet keeps running;
  press power again to use the phone normally. Falls back to a black screen without Shizuku.
- **Fast Wi-Fi link**: connects over Bluetooth, then switches to Wi-Fi automatically (the phone's regular
  hotspot, or a private no-internet hotspot it creates and sends to the tablet). Falls back to Bluetooth if
  Wi-Fi drops; reconnects by itself when you come back in range. Bluetooth is only used for car audio then.
- **Music**: play/pause/skip/seek, 👍/👎, Up Next queue, your playlists, and search (YouTube Music).
- **Smoothness**: adaptive bitrate, low-latency decoding; while on Wi-Fi the tablet pauses its own Bluetooth,
  because on the Fire HD 8 its Bluetooth scans (Alexa, fitness apps) blank Wi-Fi for ~0.5 s every ~10 s.
- Latency debugging: `adb shell setprop log.tag.AzTabTrace DEBUG` on both devices logs per-frame timings.

## How it works

Two tiny plain-Java apps (no Gradle/AndroidX). Build with `./build.sh` (needs JDK 17 and an Android SDK with build-tools 36 and platform 36; set `SDK=` in an untracked `local.env` or `ANDROID_HOME`) → `build/host.apk` (phone) and
`build/display.apk` (tablet). The tablet APK is embedded in the phone APK; when the tablet connects with an
older build, the phone pushes the new one over Bluetooth and the tablet shows the Android install prompt.

## Phone (`host/`, com.aztab.host, Android 12+)
- `HostService`: foreground service; Bluetooth RFCOMM server (+ TCP :47800 for Wi-Fi/hotspot or loopback tests).
- `ScreenStreamer`: MediaProjection → VirtualDisplay → H.264 (baseline, size/bitrate from tablet's quality preset).
  Follows rotation via `onCapturedContentResize`. `Link` drops frames until the next keyframe if the link backs up.
- `TouchService` (Accessibility): replays tablet touches as gestures; Back/Home/Recents; launches dock apps.
- `MediaWatcher` + `MediaListener` (notification access): active media session (prefers YouTube Music) → title,
  artist, art, position; play/pause/next/prev/seek.
- One-time setup via adb: `pm grant com.aztab.host android.permission.BLUETOOTH_CONNECT`,
  `cmd notification allow_listener com.aztab.host/com.aztab.host.MediaListener`, and append
  `com.aztab.host/com.aztab.host.TouchService` to `settings secure enabled_accessibility_services`.

## Tablet (`display/`, com.aztab.display, minSdk 22 / Fire OS)
- Dock (left): Back, Home (long-press = notifications), Recents, app shortcuts from the phone;
  bottom: ▶ start sharing (when not sharing), quality button (tap = cycle, long-press = settings:
  phone, orientation lock, quality).
- Video sized to the phone's aspect; music panel takes the remaining space (side panel or bottom bar).
- Test without a tablet: install display.apk on the phone and
  `am start -S -n com.aztab.display/.MainActivity --es phone tcp:127.0.0.1:47800 [--ei orient 1]`.
- Wi-Fi mode: `--es phone tcp:<phone-ip>:47800` (e.g. phone hotspot gateway).

## Quality presets (long side px / bitrate / fps)
Low 800/600k/60 · Medium 1024/1M/20 (default) · High 1280/1.6M/24 · Max 1600/2.5M/30.
Bluetooth Classic realistically carries ~1–2 Mbps; Medium/High are the sensible BT settings.

## Third-party
`host/libs/shizuku-*.jar`: [Shizuku API](https://github.com/RikkaApps/Shizuku-API) 13.1.5, Apache License 2.0.
Bundled Shizuku app: [thedjchi/Shizuku](https://github.com/thedjchi/Shizuku) v13.7.0, Apache License 2.0
(`third_party/shizuku/LICENSE`), downloaded and hash-checked by `build.sh`.
