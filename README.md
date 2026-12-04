# LAN Audio: phone → Google TV over Wi-Fi

One sideloaded Android app (Kotlin + Gradle) that streams your phone's media audio (e.g. Limusic) to your TCL Google TV as uncompressed 48 kHz / 16-bit stereo PCM over your own network. There's no Bluetooth, no Cast SDK, and no cloud.

The **same APK** goes on both devices. On a phone it opens the sender (a music-player screen: album art, title, artist, ⏮ ⏯ ⏭, and a TV bar with Start/Stop). On a TV it opens the receiver (a black screen with a fading now-playing overlay, an optional music-reactive visualizer, and a settings card on OK).

```
LanAudio/
├── settings.gradle.kts            includes :app
├── build.gradle.kts               AGP 8.7.3, Kotlin 2.0.21 (pinned)
├── gradlew / gradlew.bat / gradle/wrapper/   Gradle 8.14.3 wrapper
├── app/
│   ├── build.gradle.kts           com.lanaudio.app, minSdk 29, targetSdk 35
│   └── src/main/
│       ├── AndroidManifest.xml    phone + TV entries, leanback (required=false), both FGS types
│       ├── java/com/lanaudio/
│       │   ├── LauncherActivity.kt        opens the TV or phone screen
│       │   ├── protocol/LanAudioProtocol.kt   wire format: PCM, now-playing JSON, artwork JPEG
│       │   ├── sender/   MainActivity (P2 player UI), CaptureService, NowPlayingTracker,
│       │   │             ReceiverDiscovery, SenderState
│       │   ├── receiver/ BlackActivity (A+ overlay, settings card), ReceiverService,
│       │   │             JitterBufferPlayer, SpectrumAnalyzer, VisualizerView, ReceiverState
│       │   └── ui/       LevelMeterView, SquareFrameLayout
│       └── res/…
└── scripts/pc_receiver.py         debug receiver for a PC (writes a .wav)
```

---

## 1. Check whether Limusic allows capture (do this first)

Android lets an app block playback capture in two ways:

1. **Manifest level:** `android:allowAudioPlaybackCapture="false"`. If the app targets SDK 28 or lower, capture is off unless the app explicitly sets it to `true`.
2. **At runtime:** the app sets `AudioAttributes.setAllowedCapturePolicy(ALLOW_CAPTURE_BY_NONE/SYSTEM)` on its player.

Connect the phone with USB debugging enabled and run:

```bash
# 1. Find the exact package name
adb shell pm list packages | grep -i -E "limusic|music"

# 2. Manifest flag + target SDK  (replace <pkg>)
adb shell dumpsys package <pkg> | grep -E "targetSdk|privateFlags"
#   ✅ privateFlags contains ALLOW_AUDIO_PLAYBACK_CAPTURE  → manifest allows capture
#   ❌ flag missing                                          → capture blocked by manifest

# 3. Runtime policy: start a song in Limusic, then:
adb shell dumpsys audio | grep -A3 -i "AudioPlaybackConfiguration" | grep -i -E "usage|flags"
#   Look at the "flags=0x…" value for the USAGE_MEDIA player.
#   Bit 0x400 (NO_MEDIA_PROJECTION) set → the app blocks capture at runtime.

# Optional: inspect the manifest directly
adb shell pm path <pkg>                       # → package:/data/app/…/base.apk
adb pull /data/app/…/base.apk limusic.apk
aapt2 dump xmltree limusic.apk --file AndroidManifest.xml | grep -i allowAudioPlaybackCapture
```

**Built-in detection:** the sender checks every 10 ms buffer. If `AudioManager.isMusicActive()` is true but the captured samples have been **exact digital zeros for 4 s**, you get a "Playing app may block capture" notification and a ⚠ in the app. Opted-out apps are delivered as perfect zeros, which real music never is. The warning clears on its own once non-zero audio arrives.

Most ExoPlayer/NewPipe-style clients that target a recent SDK allow capture by default.

---

## 2. Build

**Android Studio (recommended):** *File → Open* → select the `LanAudio` folder → let Gradle sync (it downloads the Gradle 8.14.3 distribution and dependencies the first time). If Studio offers to upgrade AGP or Kotlin, accepting is fine.

**Command line** (JDK 17+; `ANDROID_HOME` set, or a `local.properties` with `sdk.dir=…`):

```bash
cd LanAudio
./gradlew :app:assembleDebug        # Windows: gradlew.bat …
# APK (install it on both the phone and the TV):
#   app/build/outputs/apk/debug/app-debug.apk
```

Use `assembleRelease` for a non-debuggable build. Both release builds are signed with your local debug key, so they install via ADB without any keystore setup.

---

### Release builds (recommended for everyday use)

Debug builds work, but release builds are smaller and run smoother, which is most noticeable on the TV. In Android Studio choose **Build → Select Build Variant…** and set **app** to **release**. ▶ Run then installs the release build. It's signed with the same key, so it installs straight over the debug one and keeps your settings.

### Version history (Git)

The project folder is a Git repository. Each working change is committed, so you can see what changed or go back. Use Android Studio's **Version Control** menu or tab, or `git log` / `git checkout <commit> -- <file>`.

## 3. Install on the phone (Galaxy S22 Ultra)

```bash
# Settings → About phone → Software information → tap "Build number" 7× → Developer options → USB debugging ON
adb devices
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

**One UI power settings (important for lock-screen survival):**
- In the app, tap **"Disable battery optimisation for this app"** and allow it.
- *Settings → Apps → LAN Audio Sender → Battery →* **Unrestricted**.
- *Settings → Battery → Background usage limits →* **Never sleeping apps** → add LAN Audio Sender.

---

## 4. Install on the TCL Google TV

1. *Settings → System → About →* click **Android TV OS build** 7× to enable Developer options.
2. *Settings → System → Developer options →* turn on **USB debugging**, then **Wireless debugging**.
3. Find the TV's IP under *Settings → Network & Internet → (your Wi-Fi)*.

```bash
# Android TV 11+/Google TV: pair once with the code shown under Wireless debugging → "Pair device with pairing code"
adb pair <TV_IP>:<PAIRING_PORT>          # enter the 6-digit code
adb connect <TV_IP>:<DEBUG_PORT>         # port shown on the Wireless debugging screen
#   Older builds with plain "Network debugging": adb connect <TV_IP>:5555 and accept the prompt on the TV

adb -s <TV_IP>:<DEBUG_PORT> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <TV_IP>:<DEBUG_PORT> shell am start -n com.lanaudio.app/com.lanaudio.LauncherActivity
```

The app then appears in the Google TV *Apps* row with its banner. You can also sideload without ADB by copying the APK with *Send Files to TV* or a USB stick, then opening it with a file manager.

---

## 5. Use it

1. **TV:** open *LAN Audio*. The screen goes black and shows "Waiting for your phone" for a few seconds.
2. **Phone:** open *LAN Audio*. If one TV is on the network it's picked automatically; otherwise tap the TV bar at the bottom (or ⚙) to choose it.
3. Tap **Start** → allow notifications/audio → in the capture dialog choose **Entire screen**.
4. Play music in Limusic, lock the phone, and put it down.

**If the TV's address changes** (e.g. moving it from Wi-Fi to Ethernet), the phone finds it again by name after two failed connection attempts and switches over by itself.

**Version check:** phone and TV compare app versions when they connect. If one is out of date, you get a clear "update the TV app" or "update the phone app" message instead of silent disconnects.

**Wake-on-LAN (experimental):** in ⚙, enter the TV's MAC address (on the TV: Settings → Network & Internet → your connection). Start then also sends a wake-up signal, and **Wake TV** sends one by hand. It only works if the TV supports waking from standby over the network.

**Song info (title, artist, artwork):** tap **Show song info** on the album-art box, or ⚙ → *Song info*, and turn on Notification access for LAN Audio. That lets the app see which song Limusic is playing; it doesn't read your notifications. (Because the app was installed with ADB/Android Studio, Android doesn't block this setting. If you ever install the APK from a file manager instead, first open *App info → ⋮ → Allow restricted settings*.)

**Phone controls:** ⏮ ⏯ ⏭ on the main screen, in the notification and on the widget control Limusic. **Drag along the progress line to seek.** Start/Stop sits under the TV name.

**Quick Settings tile:** pull down the shade twice → ✏️ edit → drag **LAN Audio** into your tiles. Tap it to start (Android's capture prompt still appears) or stop.

**Home-screen widget:** long-press the home screen → Widgets → **LAN Audio**. It shows art, title, ⏮ ⏯ ⏭ and a Start/Stop button.

**⚙ → Streaming:**
- **TV volume** slider. With **Phone volume buttons control the TV** on, the volume keys adjust the TV while streaming. The phone itself stays silent.
- **Sleep timer:** 30 / 60 / 90 min or **End of song**. It pauses Limusic, then stops streaming.
- **Stop when paused for:** never / 10 min (default) / 30 min, to save battery.

**TV remote:**

| Key | Action |
|---|---|
| Any arrow | show the now-playing overlay |
| OK | open the settings card |
| ⏯ ⏭ ⏮ (and ⏩ ⏪) | play/pause, next and previous track in Limusic on the phone, even when LAN Audio isn't on screen |
| (phone volume keys) | the TV's real volume, shown briefly on screen |
| BACK | stop the receiver and exit (closes the settings card if it's open) |
| HOME | leave it playing in the background |
| Volume, mute, power, settings | passed through untouched |

**TV settings card** (OK; ▲▼ move, ◀▶ change):
- **Show info:** 5 s, 15 s, 30 s, 1 min or **Always**. The overlay also reappears on every new song.
- **Visualizer:** Off, **Wave** (reacts to the music) or Spectrum. It shows and fades together with the overlay.
- **Colours:** Rainbow, or **Album art** (the waves take their colours from the current cover).
- **Keep screen on:** On (default) stops Google TV's screensaver from lighting the panel.
- **Start with TV:** On (default) starts listening when the TV boots, so you only press Start on the phone. Open the app once after installing for this to take effect.
- **Latency buffer:** **Auto** (default) grows after a dropout and shrinks when the network is steady. ◀▶ switches to a fixed 40–400 ms.

The top of the card shows the buffer, the clock-drift correction (in ppm) and the dropout count. The line under the title shows song progress, with elapsed time in the footer.

In **Always** mode, the info block drifts a few pixels every two minutes so nothing sits on the same pixels for hours.

---

## 6. How it works and its limits

**Lock-screen survival.** Since Android 15 QPR1, MediaProjection is stopped when the device locks, but only for sessions that created a VirtualDisplay. Audio-only sessions were exempted. This app never creates a VirtualDisplay. It also holds a foreground service (type `mediaProjection`), a `PARTIAL_WAKE_LOCK`, and Wi-Fi `LOW_LATENCY` + `HIGH_PERF` locks. If your One UI build still kills the session on lock, the `MediaProjection.Callback.onStop()` handler posts a notification saying so, instead of failing silently.

**Capture permission is single-use.** Android 14+ issues one MediaProjection token per Start. After stopping, a new Start shows the consent dialog again. This is platform policy.

**Silencing the phone speaker.** On the S22 Ultra, playback capture is taken before the phone's volume is applied, so the TV gets full-level audio even at phone volume 0. With the "Silence phone speaker" option on (the default), the app holds media volume at 0 while streaming, puts it straight back to 0 if you press the volume keys, and restores your previous volume when you stop. Use the TV remote for loudness.

**Latency.** Roughly 10 ms capture chunk + a few ms Wi-Fi + 80 ms jitter target + about 20–40 ms AudioTrack buffer ≈ **120–150 ms**. That's fine for music, not for lip-sync. Lower the target with ▼ if your Wi-Fi is clean; raise it if you hear dropouts (the status line counts `underruns`).

**Clock drift.** Phone and TV audio clocks run at very slightly different rates. The TV corrects for this continuously by nudging its playback rate by at most ±0.1 %, which is inaudible, so the buffer stays at its target. Dropping or re-buffering audio remains only as a last-resort safety net.

**Bandwidth.** 48 kHz × 16 bit × 2 ch is about 1.5 Mbit/s plus about 1.5 % header overhead, which is trivial on a home LAN. Opus isn't implemented. The header has a codec byte, so it can be added later without breaking compatibility.

**Discovery.** mDNS service type `_lanaudio._tcp`. If the TV doesn't show up, check that both devices are on the same SSID/subnet and not a guest network with client isolation, then use the manual IP field.

### Wire protocol (TCP, port 50505)

Each packet is a 28-byte big-endian header followed by little-endian interleaved PCM16:

| Offset | Size | Field |
|---|---|---|
| 0 | 4 | magic `LAUD` (0x4C415544) |
| 4 | 1 | version (1) |
| 5 | 1 | codec (1 = PCM16) |
| 6 | 1 | channels |
| 7 | 1 | flags (0) |
| 8 | 4 | sample rate |
| 12 | 4 | sequence number |
| 16 | 8 | sender `elapsedRealtimeNanos` |
| 24 | 4 | payload length |

---

## 7. Troubleshooting

| Symptom | Fix |
|---|---|
| "Playing app may block capture" | Run the ADB checks in §1. |
| Stream stops when phone locks | Check §3 power settings. Run `adb logcat -s LanAudioSender` while locking. |
| TV not discovered | Same Wi-Fi? Guest/AP isolation off? Use the manual IP. |
| Crackles / dropouts | Press ▲ on the TV a few times (raise the buffer). Move the phone closer to the router, or use 5 GHz. |
| Want to test the phone side alone | `python3 scripts/pc_receiver.py`, enter the PC's IP on the phone, and listen to `capture.wav`. |

Logs: `adb logcat -s LanAudioSender LanAudioDiscovery` (phone), `adb logcat -s LanAudioReceiver LanAudioPlayer` (TV).
