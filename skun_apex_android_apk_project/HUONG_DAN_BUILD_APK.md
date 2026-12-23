# Hướng dẫn tạo file APK SKUN LQR Studio PRO v2.5.1 (APEX 3D)

Dự án này đã tích hợp sẵn **Native Android BLE GATT Bridge** (`MainActivity.kt`) nên khi cài APK lên điện thoại, nút **CONNECT BLE** sẽ quét và kết nối trực tiếp tới ESP32 (`6e400001-b5a3-f393-e0a9-e50e24dcca9e`) mà **không bị lỗi WebView thiếu Web Bluetooth**.

## Cách 1: Build APK tự động miễn phí bằng GitHub Actions (Không cần cài Android Studio — 2 phút)
1. Giải nén file `skun_apex_android_apk_project.zip`.
2. Tạo 1 repository mới trên GitHub (ví dụ `skun-lqr-apk`) rồi tải toàn bộ các file/thư mục bên trong lên (giữ nguyên thư mục `.github/workflows/build-apk.yml`).
3. Vào tab **Actions** trên GitHub -> chọn workflow **Build SKUN LQR Studio APEX APK** (nếu chưa tự chạy thì bấm **Run workflow**).
4. Chờ khoảng 2 phút hiện dấu tích xanh ✅ -> cuộn xuống mục **Artifacts** -> bấm tải **`SkunLQRStudio-APEX-v2.5.1-APK`** (giải nén sẽ có file `SkunLQRStudio-APEX-v2.5.1.apk`), chép vào điện thoại Android và cài đặt!

## Cách 2: Build trực tiếp trên máy tính bằng Android Studio
1. Giải nén dự án và mở bằng **Android Studio** (**File -> Open**).
2. Chờ Gradle Sync xong -> chọn **Build -> Build Bundle(s) / APK(s) -> Build APK(s)**.
3. Lấy file tại: `app/build/outputs/apk/debug/app-debug.apk`.

## Quyền Bluetooth trên Android
- Android 12+: Khi bấm **CONNECT BLE** lần đầu, cho phép quyền **Thiết bị lân cận (Nearby devices)**.
- Android 7–11: Cho phép quyền **Vị trí (Location)** và bật GPS/Bluetooth (yêu cầu bắt buộc của hệ điều hành Android để quét BLE).
