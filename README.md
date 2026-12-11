# AzTab — phone → Fire tablet "car display" over Bluetooth

## Install

**Tablet (Fire HD 8 / any Android 5.1+):** open this link in the tablet's browser (Silk), then open the
downloaded file and allow installs from the browser when asked:

**https://github.com/Aer0nic/aztab/releases/latest/download/AzTabDisplay.apk**

**Phone (Android 12+):** install `AzTabHost.apk` from the [latest release](https://github.com/Aer0nic/aztab/releases/latest),
open it, and grant Bluetooth, touch control (Accessibility) and music info (Notification access).
Later tablet updates are pushed from the phone over Bluetooth automatically.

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
Low 800/600k/15 · Medium 1024/1M/20 (default) · High 1280/1.6M/24 · Max 1600/2.5M/30.
Bluetooth Classic realistically carries ~1–2 Mbps; Medium/High are the sensible BT settings.
