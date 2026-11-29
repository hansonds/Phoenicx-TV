<p align="center"><img src="assets/logo.png" width="140" alt="Phoenicx IPTV logo"></p>

<h1 align="center">Phoenicx IPTV</h1>

<p align="center">
  <a href="https://github.com/hansonds/Phoenicx-TV/releases/latest/download/PhoenicxTV.apk"><img src="https://img.shields.io/badge/Download%20APK-GitHub-181717?style=for-the-badge&logo=github&logoColor=white" alt="Download APK from GitHub"></a>
  <a href="https://aftv.news/2627204"><img src="https://img.shields.io/badge/Downloader%20Code-2627204-FF9900?style=for-the-badge&logo=amazon&logoColor=white" alt="Fire TV Downloader code 2627204"></a>
</p>

<p align="center">
  A very small IPTV player for <b>Fire TV</b>, <b>Android TV</b> and Android phones.<br>
  About 3.5 MB · no ads · no account · just your playlist and a player.
</p>

## Features

- **Ready to watch** — the built-in **South Indian Channels** playlist (Tamil, Malayalam, Telugu, Kannada, Hindi, Kids, Sports, News, Movies, Music and more) is selected on first launch.
- **Your own playlists** — add an **M3U / M3U8 link** or an **Xtream Codes** login under **Playlists**. Keep several and choose which one is active; only one is shown at a time.
- **Always up to date** — the playlist is saved on the device so the app opens instantly, and it is checked for changes in the background every time the app opens. New channels appear by themselves.
- **Simple, TV-friendly screens** — groups as coloured tiles, channels as a grid of tiles with logos (smaller tiles on TV so more fit on screen).
- **Fast channel switching** — **Up / Down** on the remote changes channel while watching; a clean black screen is shown until the new picture is ready.
- **Plays almost everything** — HLS (`.m3u8`), DASH (`.mpd`) and direct MPEG-TS streams, including channels that need a special User-Agent or Referrer.
- **Satellite channels with MPEG-2 video** (e.g. DD Free Dish feeds) show a picture on every device: when the device has no MPEG-2 decoder, the app decodes it in software. **AC-3, E-AC-3, DTS and MP2 sound** also play everywhere.
- **Audio & subtitles** — when a channel has more than one audio language or has subtitles / closed captions, press **OK** (or tap on a phone) to choose. Your choice is kept for the next channels.
- **Keeps playing for hours** — if a stream drops, stalls, or the picture freezes while the sound plays on, the player reconnects by itself. A slow connection is given time instead of being cut off, and memory use is capped so small TV sticks don't slow down.
- **Clear error screens** — when a channel can't play, the screen says why (*Channel unavailable*, *Channel offline*, *Can't reach the channel*, *Protected channel*, …) with **Retry** (waits longer for slow servers) and **Next channel**.
- **Info screen** — press **≡ (Menu)** on the remote, or long-press the picture on a phone, to see the video/audio format, the decoder in use (hardware or software), frames shown/dropped, buffer and network speed.

## Remote control

| While watching | Does |
| --- | --- |
| **Up / Down** | Previous / next channel in the group |
| **OK** | Audio & subtitles (or the channel name if there's no choice) |
| **≡ Menu** | Info screen on / off |
| **Back** | Back to the channel list (on the channel you were watching) |

On a phone: **tap** for audio & subtitles, **long-press** for the info screen.

In **Playlists**, hold **OK** on a playlist you added to remove it.

## Install

> ### 📺 Fire TV — Downloader code: **`2627204`**
> Open the **Downloader** app, type **2627204** and press Go. The APK downloads and installs straight away.

Or enter the full link in Downloader:

```
https://github.com/hansonds/Phoenicx-TV/releases/latest/download/PhoenicxTV.apk
```

**Android TV / phone:** download `PhoenicxTV.apk` from [Releases](https://github.com/hansonds/Phoenicx-TV/releases/latest) and install it. New versions install over the old one; your playlists are kept.

Works on Android 6.0 and newer, ARM devices (all Fire TV sticks, Android TV boxes and phones).

## Why it is small

Phoenicx IPTV uses the Android framework UI (no Compose, no Material library), Google's ExoPlayer (Media3) with OkHttp for playback, and a 100-line logo loader. There is no VLC. The only native code is one compact **FFmpeg** library (LGPL build, ARM only, stored compressed) that steps in for sound and MPEG-1/2 video the device can't decode itself. Hardware decoders are always tried first.

## Build

The APK is built by GitHub Actions on every push to `main` and published to Releases, signed with the keystore in `signing/`.

The FFmpeg decoder (`app/libs/media3-decoder-ffmpeg-lgpl.aar`) is built by the **Build FFmpeg decoder** workflow (`tools/ffmpeg/build.sh`): Media3 1.11.1's FFmpeg extension plus the video decoder from [androidx/media pull request #1591](https://github.com/androidx/media/pull/1591) (Apache-2.0), FFmpeg 6.0 built without GPL/nonfree components (LGPL 2.1+), and libyuv (BSD), all linked statically into one library. The exact FFmpeg and libyuv commits and the list of decoders are recorded next to the `.aar`.

## Note

Phoenicx IPTV provides **no content**. Only use playlists you are entitled to use.

<p align="center">Made with ❤️ by Hanson · MIT licence · <a href="https://phoenicx.org">phoenicx.org</a></p>
