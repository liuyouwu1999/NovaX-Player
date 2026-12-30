<div align="center">

<img src=".github/assets/icon.svg" width="144" alt="NovaX icon"/>

# NovaX Player

**Your local & NAS movie library, one tap away**

[![GitHub Release](https://img.shields.io/github/v/release/liuyouwu1999/NovaX-Player)](https://github.com/liuyouwu1999/NovaX-Player/releases)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
![Platform](https://img.shields.io/badge/platform-Android-lightgrey)
![Min API](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-green)

[中文](README.md) | English

An Android video player for local and network media. It plays from SMB, SFTP, WebDAV, Jellyfin and local storage, runs a dual playback engine (ExoPlayer + libVLC), casts over DLNA, and keeps all data on your device. You can also rename, delete and move files on your NAS from inside the app, and mark files and folders as favorites.

[Download](#download) · [Features](#features) · [Gestures](#gestures) · [Screenshots](#screenshots) · [Build from source](#build-from-source) · [Contributing](#contributing) · [License](#license)

</div>

## Download

Get the latest APK from the [Releases](https://github.com/liuyouwu1999/NovaX-Player/releases) page. APKs are split by ABI to keep each download small:

| File | Device |
|---|---|
| `NovaX-<version>-arm64-v8a.apk` | Most modern phones and tablets — pick this if unsure |
| `NovaX-<version>-armeabi-v7a.apk` | Older 32-bit devices |
| `NovaX-<version>-x86_64.apk` | Emulators and Chromebooks |

Requires Android 8.0 (API 26) or later. Every release ships with SHA-256 checksums so you can verify your download.

Access to GitHub from mainland China may require solving network reachability on your own. In-app update downloads automatically try GitHub acceleration mirrors first (gh-proxy.com → ghfast.top), move on to the next source whenever one fails, stalls, or delivers a file that does not match the official checksum, and fall back to the direct GitHub URL last. Every package is verified against the official SHA-256 checksums, and a mismatch is never installed.

Note: the in-app update checker depends on the Release asset naming `NovaX-<version>-<abi>.apk` and the tag `v<version>` — please do not change these.

## Features

Media sources:

- SMB, SFTP, WebDAV, Jellyfin and local storage; add a source once and keep using it
- The Files page can scan your LAN and find SMB and WebDAV devices on its own
- NAS passwords are encrypted with Android Keystore (AES-256-GCM) before they touch the database — no plaintext (except on the rare devices where Keystore is unavailable)
- SFTP remembers the host fingerprint from the first connection and checks it on every connection after that. If the fingerprint changes, the connection is blocked and you get a warning
- Sources you only want to browse can be saved as file-only sources. They stay out of the library

File management:

- Rename, delete and move files and create folders on SMB, SFTP, WebDAV and local sources. You can multi-select for batch operations. Jellyfin sources are read-only
- There's a Multi-select button in the top bar. Nothing is pre-selected when you enter; pick what you want
- Your account needs write permission. Anything with the same name is rejected, so no existing file gets overwritten. Deleting a folder asks for confirmation first
- Search, sort and filter by type. Images, GIFs, text files, PDFs and subtitle files open in the built-in viewers. SMI and SAMI subtitles open as text too

Favorites:

- Favorite files and folders. There's a Favorites row on the home page and a separate Favorites page
- The Favorites page has search and sorting by time or name. Tap a folder to open it
- Favorites and continue-watching entries follow a file when it's renamed or moved

Playback:

- Dual engine: ExoPlayer (Media3) as the main player, with libVLC taking over automatically for RM, RMVB, AVI, WMV, ASF and similar formats
- FFmpeg audio decoding: AC3, E-AC3 (JOC), DTS (DTS-HD) and TrueHD fall back to software decoding when silent, and the choice is remembered
- Subtitles: embedded tracks and external files in the same folder (SRT, ASS, SSA, VTT) are matched automatically, and you can switch subtitle and audio tracks on the fly. SUB/IDX image subtitles only work when playback goes through libVLC
- Three control styles, Classic, Minimal and Long-form video, under Settings → Player. The Minimal style has a "Minimal seek bar at the bottom" switch (shown when Minimal is selected) that swaps the seek bar and the button bar
- Resume positions, playback speed, audio/subtitle offset, aspect ratio, A-B loop, sleep timer, stall recovery, auto-reconnect
- RM, RMVB, AVI and other formats played through libVLC start the next episode automatically when one ends (can be turned off with Auto-play next episode). If a file is incomplete or the network drops mid-way, you get a message and Retry resumes from where it stopped
- Retry after a playback error continues from the position where it failed. Switching to a metered network (cellular, hotspot) pauses playback once per video
- Quality switching on Jellyfin sources

Casting:

- Built-in DLNA / UPnP renderer discovery and streaming — push local or NAS videos to your TV

Privacy:

- Privacy lock: lock a folder or a whole source with a 4-digit PIN, with optional fingerprint unlock. Watch history and favorites inside a locked scope are stored encrypted, and the app relocks itself when you leave it
- Incognito mode stops writing watch history

Extras:

- Thumbnail cache, folder poster wall, TMDB scraping (bring your own API key in Settings). Episodes in the same folder are grouped into a series automatically, and there's a separate watch-history page
- Picture-in-picture, background playback, notification controls and episode switching; screen orientation follows the system
- Light and dark themes. Follow the system or pick one
- UI in 简体中文, 繁體中文, English, 한국어 and 日本語. Follows the system language, or switch manually under Settings → Appearance → Language
- In-app update check (Settings → About): in-app download (SHA-256 verified), ignore a version, or download in the browser
- Settings → About can export a diagnostic log to attach when reporting a problem. It contains the app version, device model and OS version, settings, a few counts and crash records. No server addresses, file paths or accounts

No analytics, ads or tracking SDKs are bundled. Your library, playback history and source settings never leave the device.

## Gestures

Playback follows the interaction conventions of mainstream video apps. If you have used any popular video app, every control is where your fingers expect it. All parameters are adjustable under Settings → Player:

- Double-tap to seek: double-tap the left fifth of the screen to rewind and the right fifth to advance (±15 s by default; 10/15/25/30 s available, taps stack). A double-tap in the center toggles play/pause
- Long-press for speed: hold the screen to speed up (2x by default, six steps from 0.5x to 3x), release to restore. Swipe down while holding to lock in the speed so seeking won't interrupt it. Auto-mute at 3x and above is off by default and can be turned on in Settings. There's also a "left-half slow motion" option: with it on, hold the left half of the screen to play at 0.5x and the right half to speed up
- Vertical swipe: brightness on the left half of the screen, volume on the right half
- Pinch to zoom and pan the picture
- Horizontal swipe to seek, as a percentage of the video length (10% per screen by default), so it does not jump around on long videos
- Single tap toggles the control overlay. The lock button guards against accidental touches: tap once for a half lock (gestures still work), tap again to lock everything, and double-tap the lock icon to unlock
- Plus A-B looping, a sleep timer, and fine-tuned audio/subtitle offsets

With a keyboard attached (tablet, computer keyboard, remote with a keyboard):

| Key | Action |
|---|---|
| Space, Enter | Play / pause; after the video ends, press once to replay from the start |
| ←, → | Rewind / advance by the double-tap seconds |
| `[`, `]` | Speed down / up by 0.1 |
| `\` | Back to 1x |
| F | Cycle aspect ratio |
| Esc | Close the panel or menu first; exit the player if neither is open |

With the player fully locked, every key except Esc is ignored. The hardware volume keys show the player's own volume bar instead of the system panel.

## Screenshots

| Home | Library | Search | Dark theme |
|:---:|:---:|:---:|:---:|
| ![Home](screenshots/home-light.jpg) | ![Library](screenshots/library.jpg) | ![Search](screenshots/search.jpg) | ![Dark theme](screenshots/home.jpg) |
| ![Favorites](screenshots/favorites.jpg) |  |  |  |

Player (Classic style):

![Player](screenshots/player.jpg)

Player menu:

![Player menu](screenshots/player-menu.jpg)

Player (Minimal style):

![Minimal style](screenshots/player-minimal.jpg)

The screenshots cover both themes.

## Build from source

You need Android Studio with the Android Gradle Plugin 9.1+, JDK 17+, the Android SDK (compileSdk 37) and NDK / CMake. Minimum supported version is Android 8.0. Running the unit tests requires JDK 21 (needed by the Robolectric test runtime).

```bash
git clone https://github.com/liuyouwu1999/NovaX-Player.git
cd NovaX-Player
# Android Studio generates local.properties automatically, or from the command line:
./gradlew :app:assembleDebug
```

The FFmpeg extension's headers and prebuilt static libraries for each ABI are committed to the repository, so a fresh clone builds as-is. To rebuild FFmpeg itself, prepare a source tree following the [official FFmpeg documentation](https://ffmpeg.org/documentation.html).

The debug build's demo mode plays `app/src/debug/assets/sample.mp4`. To use your own clip, drop in any MP4 renamed to that filename.

## Contributing

Issues for bugs and feature requests are welcome. For pull requests, please open an issue first to discuss the approach. Commit messages should follow [Conventional Commits](https://www.conventionalcommits.org/en/v1.0.0/).

## Free, not for resale

NovaX Player is completely free. The only official distribution channels are this repository and its [Releases](https://github.com/liuyouwu1999/NovaX-Player/releases) page.

Anyone selling, bundling or otherwise charging for this software — on an app store, a website, or as an individual reseller — is committing fraud under the developer's name and is in no way affiliated with the project. Please do not pay for it; report such listings to the store in question, or let us know via an [issue](https://github.com/liuyouwu1999/NovaX-Player/issues).

## Disclaimer

This software is provided "as is", without warranty of any kind, express or implied. To the maximum extent permitted by law, the developer is not liable for any direct or indirect losses arising from the use of, or inability to use, this software.

The app only plays local and LAN files. It does not provide, store or recommend any content. You are responsible for the source and legality of everything you play with it; please follow the laws of your region.

## Third-party components

| Component | Role | License |
|---|---|---|
| [AndroidX Media3 / ExoPlayer](https://github.com/androidx/media) | Main playback engine | Apache-2.0 |
| [libVLC](https://code.videolan.org/videolan/libvlc-android) (VLC 4 EAP) | Fallback engine for RM/RMVB and similar formats | LGPL-2.1+ |
| [FFmpeg](https://ffmpeg.org) | Audio software decoding | LGPL-2.1+ (prebuilt libraries bundled) |
| [jcifs-ng](https://github.com/AgNO3/jcifs-ng) / [smbj](https://github.com/hierynomus/smbj) | SMB client | LGPL-2.1 / Apache-2.0 |
| [sshj](https://github.com/hierynomus/sshj) | SFTP client | Apache-2.0 |
| [Jetty](https://github.com/jetty/jetty.project) | Cast streaming server | Apache-2.0 / EPL |
| [jUPnP](https://github.com/jUPnP/jUPnP) | DLNA / UPnP | CDDL-1.0 |
| [OkHttp](https://github.com/square/okhttp), [Coil](https://github.com/coil-kt/coil) (incl. coil-gif), [Haze](https://github.com/chrisbanes/haze), pinyin4j, SLF4J, AndroidX Biometric and other Jetpack / AndroidX libraries | Networking and UI foundations | Apache-2.0 / BSD / MIT |

All components remain the property of their respective authors. Thanks to the open-source community.

## License

This project is licensed under the [GNU GPL v3](LICENSE). Derivative works must be licensed under the same terms and keep the copyright notice.

Copyright © 2026 NovaX Dev
