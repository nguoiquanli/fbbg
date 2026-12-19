<p align="center">
  <img src="res/drawable/app_icon.png" width="112" alt="Facebook Background Playback icon">
</p>

<h1 align="center">Facebook Background Playback</h1>

<p align="center">Keep Facebook videos and Reels playing when you switch apps or lock your screen.<br>Supports a wide range of Facebook builds up to the latest version v589.0.0.103.55.</p>

<p align="center">
  <a href="https://github.com/nguoiquanli/fbbg/releases/latest">Download</a> ·
  <a href="https://github.com/Xposed-Modules-Repo/cv.nguoiquanli.fbbg">LSPosed listing</a> ·
  <a href="https://github.com/nguoiquanli/fbbg/issues">Report an issue</a>
</p>

<p align="center"><b>Android 11+</b> · <b>LSPosed API 102</b></p>

## Features

- Keep Facebook videos and Reels playing in the background, including while the screen is locked.
- Play, pause, seek ±5 seconds on clips under 30 seconds or ±10 seconds on longer videos, and switch Reels from Android's media controls.
- Automatically enable Data Saver and lower video quality in the background, then restore your selected quality when you return.

## Install

1. Install the [latest release APK](https://github.com/nguoiquanli/fbbg/releases/latest). Enable the module in LSPosed and scope it to **Facebook** or its clones.
2. Force stop and reopen Facebook. Play a video, and enjoy Android's media controls.

**During the initial launch after applying the module, its features may not yet operate stably. Please use the app for about 5 minutes and then restart it.**

<details>
<summary>Build and publish</summary>

Build requirements: JDK 21, Android SDK Platform 35, Build Tools 35.0.0, Python 3, curl, zip, and unzip. Set `ANDROID_HOME`, `KEYSTORE_PATH`, `KEYSTORE_ALIAS`, `KEYSTORE_PASSWORD`, and `KEYSTORE_ENTRY_PASSWORD`; then run `bash build.sh release` or `bash build.sh debug`.

</details>

[GNU GPL v3](LICENSE)
