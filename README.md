# Facebook Background Playback

Module LSPosed API 102 cho Android 11 trở lên. Package module là `com.nguoiquanli.fbbg`. Chọn Facebook trong phạm vi của module rồi đóng hẳn và mở lại Facebook.

## Phát và điều khiển

Module quan sát trình phát video của Facebook, chọn video đang phát và công bố trạng thái, vị trí, tên, tác giả và ảnh bìa qua Android MediaSession. Khi có nhiều video đang chạy, module ưu tiên phần video chiếm diện tích hiển thị lớn hơn, sau đó xét lần phát gần nhất. Khi Facebook đổi Activity, vuốt hoặc giải phóng player, module chỉ cập nhật lựa chọn. Các nút video trước và kế tiếp yêu cầu chính danh sách Reels cuộn sang trang tương ứng khi danh sách hỗ trợ thao tác này.

Ảnh bìa dùng URL từ GraphQL của video hiện tại. Khi không có ảnh, MediaSession hiển thị ảnh mặc định của module. Hai nút tua ±10 giây ưu tiên biểu tượng Facebook khi tìm được đúng cặp. Nếu tài nguyên không có, module dùng cặp biểu tượng Android cũ. Khi trình phát nền riêng của Facebook tiếp quản dịch vụ, module nhường MediaSession cho Facebook.

Khi ra nền, module tạm áp dụng Data Saver và chọn track có độ phân giải thấp nhất. Khi trở lại, bộ chọn yêu cầu track cao nhất, cho bộ điều chỉnh bitrate đánh giá rồi khôi phục Auto hoặc mức thủ công. Mức thủ công được khôi phục trực tiếp. Với Auto, module giữ mức cao cho đến khi bộ giải mã nhận track mới hoặc hết 4,5 giây. Data Saver được khôi phục trên bộ nhớ đệm của trình phát. Cài đặt lưu trên đĩa vẫn do Facebook quản lý.

## Build và phát hành

Workflow **Build and release FBBg** chạy khi push lên `main` hoặc chọn **Actions → Build and release FBBg → Run workflow → main**. Cấu hình bốn repository secrets trong **Settings → Secrets and variables → Actions**.

| Secret | Giá trị |
| --- | --- |
| `KEYSTORE_B64` | Nội dung Base64 của toàn bộ tệp JKS ký bản cũ |
| `KEYSTORE_ALIAS` | Alias của private key trong JKS |
| `KEYSTORE_PASSWORD` | Mật khẩu mở JKS |
| `KEYSTORE_ENTRY_PASSWORD` | Mật khẩu private key |

Hai APK cùng package, cùng khóa ký, `versionCode=2147483647` và `versionName=5.0.0`. Chọn một APK để cài. Release có tag `2147483647-5.0.0` theo dạng `versionCode-versionName` của kho module Xposed.

| APK | Nội dung |
| --- | --- |
| `FacebookBackgroundPlayback.apk` | Bản chính thức. Workflow thu gọn mã bằng R8 và kiểm tra mã ghi log đã được loại bỏ. |
| `FacebookBackgroundPlayback-debug.apk` | Bản debug có nhật ký tập tin và thông tin chẩn đoán. |

Build cục bộ với JDK 21, Android SDK Platform 35, Build Tools 35.0.0, curl, Python 3, zip và unzip. Đặt `ANDROID_HOME`, `KEYSTORE_PATH` (đường dẫn tuyệt đối tới JKS), `KEYSTORE_ALIAS`, `KEYSTORE_PASSWORD` và `KEYSTORE_ENTRY_PASSWORD`. Chạy `bash build.sh release` hoặc `bash build.sh debug`. APK nằm trong `build/`.

## Kiểm tra

Bản 589 dùng bảng phương thức đối chiếu với CRC của 34 DEX trong base.apk. Bản Facebook khác dùng bộ dò cấu trúc khi khởi động. Khả năng tương thích của từng phiên bản phụ thuộc vào cấu trúc trình phát. Các đường phát media ngoài trình phát video đã nhận diện cần kiểm tra riêng.

Để tái lập kiểm tra tĩnh từ thư mục repo với JDK 21 và đường dẫn `base.apk` lấy từ APKM:

```sh
mkdir -p build/verify
javac -d build/verify java/com/nguoiquanli/fbbg/DexIndex.java java/com/nguoiquanli/fbbg/Resolver.java tools/VerifyProfile.java
java -Xmx1300m -cp build/verify com.nguoiquanli.fbbg.VerifyProfile /path/to/base.apk assets/facebook589.properties
```

Các bước sau cần thiết bị Android có LSPosed để xác nhận hành vi thực tế.

| Thao tác | Kết quả cần kiểm tra |
| --- | --- |
| Mở video Feed, vào toàn màn hình rồi quay lại | Video theo thao tác gốc, MediaSession chuyển đúng ID và ảnh |
| Vuốt chậm tới nửa trang Reels rồi hủy, sau đó vuốt sang trang mới | Video cũ không tự phát lại do module; video mới nhận nút điều khiển |
| Bấm Home, khóa màn hình rồi mở lại với Auto và với mức thủ công | Kiểm tra âm thanh nền, Data Saver, chuyển chất lượng và khôi phục lựa chọn |
| Nhấn tua từ thông báo và màn hình khóa | Cả hai nút di chuyển 10 giây, dừng ở giới hạn video |
| Tạm dừng bằng tay hoặc rút tai nghe | Video giữ trạng thái tạm dừng qua các lần đổi giao diện |

### Nhật ký mỗi lần chạy

Bản debug tự tạo một tệp `fbbg-<ngày-giờ>-<PID>.txt` trong `/sdcard/Download/fbbg` khi gắn vào tiến trình chính của Facebook. Tệp ghi thời điểm gắn hook, chuyển nền, đổi player, nhận nút trước/sau, điều kiện chuyển trang, thay đổi MediaSession và lỗi của module. Nếu Android buộc dừng tiến trình, những dòng đã ghi vẫn nằm trong tệp. Tiến trình mới tạo tệp mới và ghi lý do lần thoát trước nếu Android cung cấp.

## Giấy phép

Mã nguồn module sử dụng GNU GPL phiên bản 3. Xem [LICENSE](LICENSE).
