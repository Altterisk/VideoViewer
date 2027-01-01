# Video Viewer

[![Release](https://img.shields.io/github/v/release/Altterisk/VideoViewer)](https://github.com/Altterisk/VideoViewer/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/Altterisk/VideoViewer/total)](https://github.com/Altterisk/VideoViewer/releases)
[![Android 7.0+](https://img.shields.io/badge/Android-7.0%2B-3DDC84?logo=android&logoColor=white)](#download)
[![License: GPL-3.0](https://img.shields.io/badge/license-GPL--3.0-blue)](LICENSE)

A simple video player for Android. Free, open source, no ads, no account, no tracking. Install it, open a video, done.

It has every feature I could think of that a video player should have, without getting in your way.

> **Made with AI.** This app was written by an AI coding assistant (Claude by Anthropic) from my requests,
> and tested by me on a real phone and an emulator. Bugs are possible: please report them in [Issues](https://github.com/Altterisk/VideoViewer/issues).

[![Library](docs/screenshots/library.jpg)](docs/screenshots/library.jpg)
[![Timeline preview](docs/screenshots/seek-preview.jpg)](docs/screenshots/seek-preview.jpg)
[![Playback speed](docs/screenshots/speed.jpg)](docs/screenshots/speed.jpg)
[![Episodes](docs/screenshots/episodes.jpg)](docs/screenshots/episodes.jpg)
[![Player menu](docs/screenshots/player-menu.jpg)](docs/screenshots/player-menu.jpg)
[![Double-tap seek](docs/screenshots/double-tap.jpg)](docs/screenshots/double-tap.jpg)

## Features

- Playback speed from 0.25× to 4×, with clean audio at high speed (keep voice pitch on or off)
- Press and hold for temporary fast playback
- Timeline preview: drag the progress bar to see the frame and exact time above your finger
- Double-tap left or right to skip (adjustable, taps add up), swipe sideways to seek
- Swipe for volume (boost up to 200%) and brightness
- Resumes every video where you stopped, with "Continue watching"
- Groups videos into series by file name and plays the next episode automatically
- Watched marks and progress bars in the library
- Search, sort, folder view and hidden folders
- Built-in folder browser for phone storage and SD card: play a whole folder, or pick several files to play as a playlist. Pull down to refresh and see videos you just copied in
- A video opened on its own continues with the next one in its folder
- Background play with a media notification, and picture-in-picture
- A-B repeat and sleep timer
- Equalizer presets, bass boost and virtualizer
- Subtitles: embedded tracks or .srt / .vtt / .ass files, loaded automatically when named like the video. Adjust timing, size, color, outline, background and position while you watch
- Audio track selection, repeat and shuffle
- Screen lock, Fit / Crop / Stretch, pinch to zoom, rotation modes
- Frame screenshots, clock and battery while playing
- Opens videos and stream links (including HLS) from other apps, or a URL you paste
- Share, view properties of, or delete videos
- Updates itself: checks GitHub for a new release once a day, shows what's new and installs it in the app (can be turned off)
- Crash logs you can view, copy or report on GitHub; nothing is sent unless you choose to
- No ads, no tracking, no internet needed for local videos. The only connection the app makes on its own is the update check

## Download

Get `VideoViewer.apk` from the [latest release](https://github.com/Altterisk/VideoViewer/releases/latest) and open it on your phone. Android will ask you to allow installing apps from that source. Requires Android 7.0 or newer.

After that the app tells you when a new version is out and installs it for you, keeping your progress and settings. What changed in each version is in the [change log](CHANGELOG.md).

## Build

Requires JDK 17 and the Android SDK (platform 35).

```sh
./gradlew assembleRelease
```

The APK is written to `app/build/outputs/apk/release/`.

## Credits

- [AndroidX Media3](https://developer.android.com/media/media3) (ExoPlayer) for playback
- Screenshots show *Big Buck Bunny* and *Sintel*, © Blender Foundation, [CC BY 3.0](https://creativecommons.org/licenses/by/3.0/)

## License

GPL-3.0. See [LICENSE](LICENSE). You can use, change and share this app, as long as what you share stays open source under the same license.
