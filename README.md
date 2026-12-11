<p align="center">
  <img src="res/drawable/app_icon.png" width="112" alt="Biểu tượng Facebook Background Playback">
</p>

# Facebook Background Playback

Nghe video và Reels của Facebook khi chuyển ứng dụng hoặc khóa màn hình. Điều khiển phát, tạm dừng, tua ±10 giây và chuyển Reel từ MediaSession.

**Android 11+** · **LSPosed API 102** · **Package `cv.nguoiquanli.fbbg`**

| Tải xuống | Dùng khi |
| --- | --- |
| [APK chính thức](https://github.com/nguoiquanli/fbbg/releases/download/2147483647-5.0.0/FacebookBackgroundPlayback.apk) | Sử dụng hằng ngày |
| [APK debug](https://github.com/nguoiquanli/fbbg/releases/download/2147483647-5.0.0/FacebookBackgroundPlayback-debug.apk) | Gửi log tại `/sdcard/Download/fbbg` |
| [Kho module LSPosed](https://github.com/Xposed-Modules-Repo/cv.nguoiquanli.fbbg/releases) | Tìm bản chính thức trong kho module |

## Cài đặt

1. Cài một trong hai APK. Nếu đang dùng package cũ `com.nguoiquanli.fbbg`, hãy tắt module cũ trong LSPosed để tránh hai module cùng hook Facebook.
2. Bật module mới trong LSPosed và chọn **Facebook** hoặc **Facebook Morphe**.
3. Buộc dừng Facebook rồi mở lại. Phát video và thử bấm Home để kiểm tra điều khiển media.

Module giảm chất lượng và bật Data Saver khi phát nền. Khi quay lại Facebook, module khôi phục chế độ chất lượng đã chọn. Mã nhận diện player được đối chiếu với Facebook 589.0.0.103.55. Mức tương thích của bản Facebook khác phụ thuộc vào các điểm hook tìm được.

<details>
<summary>Build từ mã nguồn</summary>

Cần JDK 21, Android SDK Platform 35, Build Tools 35.0.0, Python 3, curl, zip và unzip. Đặt `ANDROID_HOME` và các biến ký APK `KEYSTORE_PATH`, `KEYSTORE_ALIAS`, `KEYSTORE_PASSWORD`, `KEYSTORE_ENTRY_PASSWORD`. Chạy `bash build.sh release` hoặc `bash build.sh debug`. APK nằm trong `build/`.

Workflow **Sync official APK to LSPosed** xuất bản APK chính thức sau khi Release gốc thành công. Để bật, đặt secret `LSPOSED_RELEASE_TOKEN` có quyền **Contents: Read and write** trên repo `Xposed-Modules-Repo/cv.nguoiquanli.fbbg`. Có thể chạy workflow thủ công để đồng bộ Release đã có.

</details>

[GNU GPL v3](LICENSE) · [Báo lỗi](https://github.com/nguoiquanli/fbbg/issues)
