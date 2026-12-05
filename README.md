# LAN Audio

Stream whatever your Android phone is playing to an Android / Google TV on the same network. By default the audio is uncompressed 48 kHz / 16-bit stereo PCM over TCP, with an optional compressed (Opus) mode for weaker connections. Nothing leaves your network: no Cast, no Bluetooth, no account.

It's one APK. Installed on a phone, it opens the sender: a now-playing screen with a Start/Stop button for the TV. Installed on a TV, it opens the receiver: a black screen with a now-playing overlay, an optional visualizer, and a small settings card.

Requirements: Android 10 or newer on the phone (needed for playback capture), and Android TV / Google TV 10 or newer on the TV.

## Download

Get the latest APK from the [Releases page](https://github.com/Kryosaki/LanAudio/releases/latest), or use this link, which always points to the newest version:

```
https://github.com/Kryosaki/LanAudio/releases/latest/download/LanAudio.apk
```

**On the phone:** open that link in your browser and install it. Android will ask you to allow installs from your browser the first time.

**On the TV:** the easiest way is the free [Downloader](https://www.aftvnews.com/downloader/) app from the Google Play Store.

1. Install Downloader on the TV and open it.
2. Enter the code **5248105** in its address box and press Go. (Typing the full link above works too.)
3. Allow Downloader to install apps when the TV asks (Settings, Apps, Security & restrictions, Unknown sources).
4. Install LAN Audio, then open it from the Apps row.

After the first install, both devices update themselves from this page.

## Building

Open the project folder in Android Studio and let Gradle sync. To build from the command line instead (JDK 17+ and the Android SDK are required):

```bash
./gradlew :app:assembleRelease      # Windows: gradlew.bat :app:assembleRelease
```

The APK ends up in `app/build/outputs/apk/release/`. Release builds are signed with your local debug key, so they install over debug builds without any keystore setup.

## Installing

**Phone:** enable USB or wireless debugging, then run the app from Android Studio, or use `adb install -r <apk>`.

**TV:** on the TV, go to Settings, System, About and press "Android TV OS build" seven times. Then turn on Wireless debugging under Developer options and pair:

```bash
adb pair <tv-ip>:<pairing-port>     # enter the code shown on the TV
adb connect <tv-ip>:<debug-port>
adb -s <tv-ip>:<debug-port> install -r <apk>
```

After the first install, both devices can update themselves (see below).

Some phones are aggressive about killing background apps. If streaming stops after the screen locks, set LAN Audio's battery usage to Unrestricted. On Samsung phones, also add it to "Never sleeping apps".

## Using it

1. Open LAN Audio on the TV. It waits for a phone.
2. Open it on the phone. If there's one TV on the network it's picked automatically. Otherwise, tap the TV name to choose one, or enter the IP by hand.
3. Tap Start and accept Android's capture prompt.
4. The first time a phone connects, the TV shows a 4-digit code. Enter it on the phone. The TV remembers the phone after that.
5. Play music. You can lock the phone.

Other things on the phone side:

- **Song info:** grant notification access when asked. The app uses it to read the current media session (title, artist, artwork, position). It doesn't read your notifications.
- **Controls:** previous, play/pause and next work from the app, the notification, the home-screen widget, and the TV remote. Drag the progress line to seek.
- **Volume:** with "Phone volume buttons control the TV" on, the volume keys set the TV's volume and the phone stays silent.
- **Quick Settings tile and widget:** both can start and stop streaming.
- **Sleep timer** (30/60/90 min or end of song) and **auto-stop** after the music has been paused for a while.
- **Wake-on-LAN:** if your TV supports waking over the network, enter its MAC address and Start will try to wake it.
- **Audio quality:** Lossless (about 1.5 Mbit/s) or Compressed (Opus at 160 kbit/s). Compressed is worth trying if the audio skips on Wi-Fi.
- **Share logs:** collects the phone's log and, if a TV is connected, the TV's too, and opens the share sheet. Handy when something goes wrong on the TV.

On the TV, any arrow key shows the overlay, and OK opens the on-screen controls and settings. Media keys on the remote control the phone's player. The settings cover how long the info stays up, whether new songs light the screen, the visualizer, colours, keeping the screen on, starting on boot, the latency buffer, paired phones, and updates.

If the TV's IP changes (for example when you switch it from Wi-Fi to Ethernet), the phone looks for it by name and reconnects.

## Updates from GitHub

The app can check this repository's GitHub Releases and install a newer APK itself. To set that up for your own fork:

1. Set your repository in `gradle.properties`:
   ```
   lanaudio.updateRepo=your-name/LanAudio
   ```
2. Releases must be signed with the same key as the copy already installed, or Android will refuse the update. The workflow in `.github/workflows/release.yml` signs with your debug key, which it reads from a repository secret. On Windows, copy the key with:
   ```powershell
   [Convert]::ToBase64String([IO.File]::ReadAllBytes("$env:USERPROFILE\.android\debug.keystore")) | Set-Clipboard
   ```
   (`base64 -w0 ~/.android/debug.keystore` on Linux and macOS). Then add it on GitHub under Settings, Secrets and variables, Actions, as a secret named `DEBUG_KEYSTORE_BASE64`.
3. Install a build that includes the updater on both devices, the usual way.
4. To ship an update, publish a release on GitHub with a tag like `v2.3.1`. The workflow builds the APK with that version number and attaches it to the release.

Phones check when the app opens, and TVs check every few hours. On Android 12 and newer, updates install without a prompt. Older versions show the normal install screen. The first time the app opens after an update, it shows that release's notes, so write a few lines in the release description. The app only downloads from `github.com/<your repo>/releases/download/` over HTTPS.

The keystore is never committed (`*.keystore` is in `.gitignore`). If you'd rather not keep your debug key on GitHub, create a dedicated release key and change the workflow to use it. Devices with the old build then need one manual reinstall.

## When it doesn't work

| Problem | What to try |
|---|---|
| "The app may block capture" | Some apps opt out of playback capture, and Android delivers silence for them. See below. |
| Streaming stops when the phone locks | Battery settings above. Check `adb logcat -s LanAudioSender`. |
| The TV isn't found | Both devices must be on the same network. Guest networks often block devices from seeing each other. Enter the IP by hand. |
| Dropouts | Leave the buffer on Auto for a few minutes, or raise it in the TV settings. 5 GHz Wi-Fi or Ethernet on the TV helps. |
| Version message on either screen | Update the older device. |

To check whether a music app allows capture:

```bash
adb shell dumpsys package <package> | grep -E "targetSdk|privateFlags"
```

If `ALLOW_AUDIO_PLAYBACK_CAPTURE` is missing from the flags, the app blocks capture and there's nothing LAN Audio can do about it.

## How it works

The phone captures media audio with `AudioPlaybackCaptureConfiguration` from an audio-only MediaProjection. Because it never creates a virtual display, Android 15 doesn't stop it when the screen locks. Audio goes out in 10 ms packets over TCP port 50505. The phone finds the TV through mDNS (`_lanaudio._tcp`).

On the TV, a jitter buffer feeds an `AudioTrack`. The phone and TV clocks never run at exactly the same speed, so the TV adjusts its playback rate by up to 0.1% to keep the buffer steady. End-to-end latency is usually 120-200 ms, which is fine for music but not for video.

Each packet has a 28-byte big-endian header:

| Offset | Size | Field |
|---|---|---|
| 0 | 4 | magic `LAUD` |
| 4 | 1 | version (1) |
| 5 | 1 | type: 1 PCM, 2 Opus, 0x10 song info, 0x11 artwork, 0x12 volume, 0x13 hello, 0x14 command, 0x15 pairing, 0x16 logs |
| 6 | 1 | channels |
| 7 | 1 | flags |
| 8 | 4 | sample rate |
| 12 | 4 | sequence number |
| 16 | 8 | sender timestamp (ns) |
| 24 | 4 | payload length |

PCM payloads are little-endian 16-bit interleaved. The control types carry small JSON objects, and artwork is a JPEG. `scripts/pc_receiver.py` is a bare-bones receiver for a PC that writes a WAV file, which is handy for testing the phone side on its own.

Pairing keeps other devices on your network from taking over the TV. It isn't encryption: anyone on the same network can still see the audio go by.
