<p align="center">
  <img src="res/drawable/app_icon.png" width="112" alt="Facebook Background Playback icon">
</p>

<h1 align="center">Facebook Background Playback</h1>

<p align="center">Keep Facebook videos and Reels playing when you switch apps or lock your screen.</p>

<p align="center">
  <a href="https://github.com/nguoiquanli/fbbg/releases/latest">Download</a> ·
  <a href="https://github.com/Xposed-Modules-Repo/cv.nguoiquanli.fbbg">LSPosed listing</a> ·
  <a href="https://github.com/nguoiquanli/fbbg/issues">Report an issue</a>
</p>

**Android 11+** · **LSPosed API 102** · **Package:** `cv.nguoiquanli.fbbg`

## Features

- Keep Facebook videos and Reels playing in the background, including while the screen is locked.
- Play, pause, seek ±10 seconds, and switch Reels from Android's media controls.
- Automatically enable Data Saver and lower video quality in the background, then restore your selected quality when you return.

## Install

1. Download the [official APK](https://github.com/nguoiquanli/fbbg/releases/latest) for everyday use. For diagnostics, install the [debug APK](https://github.com/nguoiquanli/fbbg/releases/latest); it saves logs under `/sdcard/Download/fbbg`.
2. If you used the old package `com.nguoiquanli.fbbg`, disable it in LSPosed. Enable this module and scope it to **Facebook** or **Facebook Morphe**.
3. Force stop and reopen Facebook. Play a video, then press Home to use Android's media controls.

Compatibility has been studied against Facebook 589.0.0.103.55. Other versions depend on whether the module can identify their corresponding player hooks.

<details>
<summary>Build and publish</summary>

Build requirements: JDK 21, Android SDK Platform 35, Build Tools 35.0.0, Python 3, curl, zip, and unzip. Set `ANDROID_HOME`, `KEYSTORE_PATH`, `KEYSTORE_ALIAS`, `KEYSTORE_PASSWORD`, and `KEYSTORE_ENTRY_PASSWORD`; then run `bash build.sh release` or `bash build.sh debug`. Output APKs are in `build/`.

The build workflow publishes signed APKs when `main` changes or when run manually.

</details>

[GNU GPL v3](LICENSE)
