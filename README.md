# MiHD Voice

Ứng dụng trợ lý giọng nói độc lập dành cho Android TV, dự án tách biệt với MiHD TiVi và tvOS Launcher.

## Tính năng trong bản nền 1.0.0

- Giao diện trợ lý dạng thanh capsule mảnh ở mép dưới màn hình, nền kính tím trong mờ, logo MHD trong vòng tròn RGB và viền Cyan–xanh dương–tím chuyển động.
- Sóng âm hiển thị khi đang nghe; khi có kết quả nhận dạng, sóng âm được thay bằng câu lệnh dạng chữ ngay trong thanh.
- Nhận diện giọng nói tiếng Việt qua Android `SpeechRecognizer`.
- Chuyển câu lệnh kênh sang `com.mhd.tivi/.MainActivity` bằng `ACTION_SEARCH`.
- Tìm kiếm YouTube qua URL kết quả tìm kiếm, ưu tiên ứng dụng YouTube TV/YouTube đã cài.
- Mở MHD Store bằng lệnh “Mở cửa hàng ứng dụng” hoặc “Mở cửa hàng”.
- Mở MHD Sports bằng lệnh “Mở app thể thao” hoặc “Mở ứng dụng thể thao”.
- Mở trang Settings, Wi-Fi, Bluetooth, âm thanh, màn hình và ứng dụng.
- GitHub Actions tự build APK debug.

## Build APK bằng GitHub

1. Tạo repository GitHub mới, ví dụ `Mhd-Voice`.
2. Giải nén toàn bộ nội dung ZIP này.
3. Upload toàn bộ thư mục và tệp lên nhánh `main` của repository.
4. Mở tab **Actions**.
5. Chọn workflow **Build MiHD Voice APK** và chạy hoặc chờ workflow tự chạy sau khi push.
6. Mở lần chạy thành công, tải artifact **Mhd-Voice-APK**.
7. Giải nén artifact để lấy `app-debug.apk`.

## Đọc kết quả bằng Microsoft Edge TTS (bản sửa xác thực v2 – 1.3.0)

- MiHD Voice sử dụng Microsoft Edge online Text-to-Speech để đọc tiếng Việt, không cần đăng ký tài khoản FPT.AI và không cần nhập API Key.
- Giọng mặc định: `vi-VN-HoaiMyNeural` (nữ). Có thể đổi trong `Speaker.kt` sang `vi-VN-NamMinhNeural` (nam).
- Kết quả MP3 được nhận qua WebSocket, lưu tạm trong cache ứng dụng và phát bằng MediaPlayer. File tạm được xóa sau khi phát xong hoặc khi người dùng dừng.
- Khi có nội dung mới, MiHD Voice hủy yêu cầu/phát âm thanh trước đó. Khi thẻ thông tin bị đóng, hàm `speaker.stop()` dừng cả kết nối lẫn phát âm thanh.
- Android TextToSpeech vẫn được giữ làm dự phòng nếu TV có cài giọng `vi-VN`. Xiaomi firmware chỉ có tiếng Trung/Anh sẽ không có giọng dự phòng tiếng Việt.
- Cần Internet để sử dụng Edge TTS. Giao thức Edge TTS là giao thức không công khai, được cộng đồng reverse-engineer; Microsoft có thể thay đổi token, endpoint hoặc giới hạn truy cập bất cứ lúc nào. Đây không phải API chính thức có SLA và không thể cam kết hoạt động liên tục.
- Không cần API Key riêng của người dùng. Giao thức Edge Read Aloud không phải API công khai có SLA; Microsoft có thể thay đổi token, endpoint hoặc giới hạn truy cập bất cứ lúc nào, nên không thể cam kết hoạt động liên tục.
- Chẩn đoán: `adb logcat -s MhdVoiceTts`. Các log chính gồm kết nối WebSocket, số byte MP3 nhận được và trạng thái phát.

Giọng tiếng Việt được liệt kê trong danh mục giọng Microsoft là `vi-VN-HoaiMyNeural` và `vi-VN-NamMinhNeural`. Tham khảo [Microsoft Speech language support](https://learn.microsoft.com/en-us/azure/ai-services/speech-service/language-support) và [Edge TTS protocol implementation notes](https://github.com/thangvv-tech/edge-tts).


### Kiểm chứng token v2

Thuật toán trong `Speaker.kt` đã được biên dịch độc lập bằng Kotlin và đối chiếu với vector kiểm thử công khai của triển khai tham chiếu `rany2/edge-tts`:

- Unix timestamp kiểm thử: `1791888000`
- Token đầu ra mong đợi: `492D7694A183A45E-56E821F95D4579C5B7C7E33DC7303FF379EC36D510213555BBBB9EB17EF15876`
- Kết quả Kotlin độc lập: trùng khớp toàn bộ 80 ký tự.

Việc khớp vector xác nhận phần tạo token; chưa thay thế cho kiểm thử kết nối WebSocket thực tế trên TV.
