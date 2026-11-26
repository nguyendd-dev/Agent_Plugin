# 🤖 Agent Squad Monitor — Android Studio Plugin (for Google Antigravity `agy`)

**Agent Squad Monitor** là plugin dành cho **Android Studio** (và IntelliJ IDEA), giúp điều phối đội ngũ AI Agents chạy bằng **Google Antigravity CLI (`agy`)** theo mô hình **Multi-Agent Squad** (`Manager`, `Dev UI 1..N`, `Dev Function 1..N`, `Test Agent`) và theo dõi tiến độ trực quan theo thời gian thực ngay trong IDE.

---

## 📦 1. Tải & Cài đặt nhanh cho Đồng nghiệp (Chỉ mất 30 giây)

Bạn có thể bấm tải trực tiếp gói cài đặt **`.zip`** bản mới nhất (**`v11`**) ngay tại đây hoặc ở mục **Releases** bên góc phải màn hình GitHub:

- 👉 **[⬇️ BẤM VÀO ĐÂY ĐỂ TẢI NGAY `Agent-Squad-Monitor.zip` (GitHub Release)](https://github.com/nguyendd-dev/Agent_Plugin/releases/latest/download/Agent-Squad-Monitor.zip)**
- *(Hoặc tải từ danh sách file trong repo: [Agent-Squad-Monitor.zip](./Agent-Squad-Monitor.zip) / [releases/Agent-Squad-Monitor.zip](./releases/Agent-Squad-Monitor.zip))*

### Các bước cài vào Android Studio:
1. Tải file **`Agent-Squad-Monitor.zip`** về máy.
2. Mở **Android Studio** → vào **File → Settings** (hoặc **Preferences** trên macOS) → chọn mục **Plugins**.
3. Bấm vào biểu tượng bánh răng **⚙️** ở góc trên → chọn **`Install Plugin from Disk...`**.
4. Chọn file **`Agent-Squad-Monitor.zip`** vừa tải → bấm **OK** → bấm **Restart IDE**.
5. Sau khi Android Studio mở lại, nhìn thanh công cụ bên phải màn hình sẽ thấy tab **`Agent Squad Monitor`** (đèn xanh `● Server: http://127.0.0.1:18923`).

---

## 🛠️ 2. Yêu cầu chuẩn bị trên máy (Chỉ cài 1 lần đầu)

Để Plugin gọi được đội ngũ Agent và nhận sự kiện thời gian thực, máy tính của bạn cần có:

1. **Google Antigravity CLI (`agy`)**:
   - Đã cài đặt trong `PATH` và đăng nhập tài khoản (kiểm tra bằng cách mở Terminal gõ `agy --version` và `agy models`).
2. **Python 3 (`python` hoặc `python3`)**:
   - Dùng để chạy script cầu nối `.agents/notify_plugin.py` bắn sự kiện từ `agy` về Android Studio (kiểm tra bằng `python --version`).
3. **Figma MCP Server** *(Nếu cần cho AI tự đọc thiết kế từ link Figma)*:
   - Đã đăng ký Figma MCP trong cấu hình MCP của `agy`.
4. **Cài đặt bộ Skills Google Android & UI/UX Global (Khuyên dùng)**:
   - Mở Terminal và chạy lệnh dưới đây (1 lần duy nhất) để trang bị bộ kỹ năng Material 3, Android Clean Architecture, Compose, AppWidget và Testing chính chủ cho `agy`:
   ```bash
   npx -y skills add wshobson/agents@mobile-android-design -g -y -a antigravity
   npx -y skills add ceorkm/mobile-app-ui-design@mobile-app-ui-design -g -y -a antigravity
   npx -y skills add affaan-m/ecc@android-clean-architecture -g -y -a antigravity
   npx -y skills add jeffallan/claude-skills@kotlin-specialist -g -y -a antigravity
   npx -y skills add albermonte/android-skills@material-3-expressive -g -y -a antigravity
   npx -y skills add android/skills@edge-to-edge -g -y -a antigravity
   npx -y skills add android/skills@adaptive -g -y -a antigravity
   npx -y skills add android/skills@testing-setup -g -y -a antigravity
   npx -y skills add android/skills@jetpack-compose-performance -g -y -a antigravity
   npx -y skills add android/skills@navigation-3 -g -y -a antigravity
   npx -y skills add android/skills@anr-audit-and-fix -g -y -a antigravity
   npx -y skills add android/skills@r8-analyzer -g -y -a antigravity
   ```

---

## 🚀 3. Cơ chế hoạt động của Đội ngũ Agent Squad

Khi bạn bấm chạy, bạn **chỉ cần ra lệnh cho 1 đầu mối duy nhất là `Manager`**. Plugin sẽ tự động giải nén bộ cấu hình `.agents/` vào dự án Android đang mở (và tự thêm `.agents/` vào `.gitignore` để không làm bẩn Git của dự án):

1. **🧠 `Manager` (Tech Lead & Điều phối viên):**
   - Chạy script hộp đen `scout_android.py` trong `0.2s` để nhận diện toàn bộ kiến trúc dự án (`BaseActivity`, `BaseFragment`, `BaseViewModel`, Hilt/Koin, Compose/DataBinding, Product Flavors `devDebug`/`prodDebug`).
   - Khóa trước các file Contract dùng chung (`UiState`, `Domain Models`, `Repository` interface) và tài nguyên gốc (`colors.xml`, `themes.xml`, `strings.xml`) trong 1–2 turn đầu.
   - **Tự động tách nhánh song song (Auto-Sharding):**
     - Nếu lượng UI lớn (≥ 4 màn hình): Tự động đẻ ra **2–4 `Dev UI` chạy song song** (`Dev UI 1 (Home & Info)`, `Dev UI 2 (Usage & Boost)`, `Dev UI 3 (Widget & Settings)`...), mỗi con phụ trách danh sách file riêng biệt, không bao giờ đè file của nhau.
     - Nếu lượng Logic lớn (≥ 4 class nghiệp vụ): Tự động đẻ ra **2–3 `Dev Function` chạy song song** (`Dev Function 1 (Data & Repo)`, `Dev Function 2 (ViewModels)`, `Dev Function 3 (Widgets & Services)`).
2. **🎨 `Dev UI` (Chuyên gia Giao diện Compose / XML & Figma MCP):**
   - Đọc thiết kế từ Figma MCP theo đúng Frame/Node ID được giao, áp dụng skill `android-ui-ux-reskin` (nhúng sẵn trong plugin) để code giao diện chuẩn từng pixel và bảo toàn 100% `@+id/` khi Reskin.
3. **⚙️ `Dev Function` (Chuyên gia MVVM, ViewModel, Repository & Service):**
   - Kế thừa đúng các class `BaseViewModel` / `BaseRepository` có sẵn của dự án để viết tầng logic, DataSource, AppWidget, Service và Dependency Injection.
4. **🧪 `Test Agent` (Chuyên gia Kiểm thử 3 tầng):**
   - Sau khi các nhánh `Dev UI` và `Dev Function` ghi xong file, **1 `Test Agent` duy nhất** sẽ chạy script hộp đen `run_android_checks.py` để kiểm định:
     - **Tier 1:** Viết & chạy JVM Unit Tests (`src/test/`).
     - **Tier 2:** Chạy `./gradlew assembleDebug` bắt toàn bộ lỗi Kotlin, DataBinding/ViewBinding, Compose và AAPT2 đa ngôn ngữ.
     - **Tier 3:** Nếu phát hiện đang bật máy ảo / cắm điện thoại qua `adb devices`, tự động cài APK, mở màn hình và kiểm tra log crash `AndroidRuntime:E`.

---

## 🖥️ 4. Hướng dẫn sử dụng Giao diện (2 Tab Chế độ)

### Tab 1: `1. Full Project (PRD & Figma)` — Dùng cho việc lớn / toàn dự án
Dùng khi **làm dự án mới từ PRD**, **Reskin toàn bộ ứng dụng**, hoặc **Merge nhánh Git**:
- **`PRD Document:`** Bấm icon thư mục 📁 để chọn file đặc tả (`.pdf`, `.md`, `.txt`). *Có thể để trống nếu chỉ Reskin theo Figma hoặc chạy lệnh Git Merge.*
- **`Figma File URL:`** Dán link file thiết kế Figma tổng của dự án.
- **`Custom Prompt:`** Nhập yêu cầu cụ thể cho `Manager` (hoặc bỏ trống nếu muốn tự động làm toàn bộ theo PRD & Figma).
- Bấm nút **`▶ Start Full Flow`** để bắt đầu.

### Tab 2: `2. Edit Screen / Small Feature` — Dùng khi sửa lẻ 1 màn hình hoặc 1 tính năng nhỏ
Khi chọn Tab 2, plugin sẽ tự động ngắt file PRD tổng ra để AI chỉ tập trung sửa đúng màn hình bạn chỉ định (nhanh và cực kỳ tiết kiệm token):
- **`Target Screen:`**
  - Bấm nút **`Current File`** để tự động lấy ngay file `Activity` / `Fragment` / `Composable` / `XML Layout` bạn đang mở trên màn hình Editor của Android Studio!
  - Hoặc bấm icon 📁 để chọn file từ `app/src/main`.
- **`Figma Node ID:`** Nhập mã node của màn hình cần sửa trên Figma (ví dụ: `124:582` hoặc `124-582`).
- **`Figma File URL:`** Dán link Figma. *Mẹo: Nếu bạn copy link 1 frame trên Figma có đuôi `?node-id=124-582` dán vào đây, plugin sẽ tự động bóc tách `124:582` điền luôn vào ô `Figma Node ID` cho bạn!*
- **`What to Change:`** Mô tả thay đổi bạn muốn làm trên màn hình đó.
- Bấm nút **`▶ Run Screen Edit`** để bắt đầu.

---

## 🎛️ 5. Giải thích các nút trên Thanh công cụ & Bảng theo dõi

| Nút / Điều khiển | Công dụng |
| :--- | :--- |
| **`▶ Start Full Flow` / `▶ Run Screen Edit`** | Khởi chạy phiên làm việc mới theo Tab đang mở (nếu để trống tất cả các ô, plugin sẽ bật cảnh báo chặn lại để tránh tốn token nhầm). |
| **`⏯ Continue`** | **Cực kỳ quan trọng:** Khi phiên đang chạy mà bị rớt mạng, **mất điện tắt máy**, hoặc bạn bấm `Stop` tạm dừng — khi mở lại Android Studio chỉ cần bấm **`Continue`**, AI sẽ đọc lại mã phiên trong `.agents/.last-conversation-id`, kiểm tra `git status` và làm tiếp đúng phần còn dở! |
| **`⏸ Stop`** | Dừng ngay tiến trình `agy` đang chạy. |
| **`🗑 Clear`** | Xóa sạch toàn bộ nội dung trong các ô nhập ở cả 2 Tab, xóa thẻ Agent và làm mới khung log. |
| **`[✓] Auto-approve`** | Tự động truyền `--dangerously-skip-permissions` để `agy` chạy ngầm được phép gọi Figma MCP, sửa file và chạy Gradle không bị dừng hỏi quyền. **Luôn để tích chọn `✓`**. |
| **`Effort: [ default ▼ ]`** | Chọn độ sâu suy nghĩ của AI (`--effort`): chọn **`low` / `medium`** khi sửa giao diện nhỏ / Reskin để chạy nhanh & tiết kiệm token; chọn **`high` / `xhigh`** khi thiết kế kiến trúc lớn hoặc gỡ bug/conflict khó. |
| **`⬇ Setup .agents/`** | Khởi tạo hoặc nâng cấp bộ file `.agents/` trong dự án lên bản mới nhất của plugin. |
| **`⚙️` (Settings)** | Đổi Port HTTP cục bộ (mặc định `18923` — tự động nhảy sang port trống nếu mở nhiều cửa sổ Android Studio cùng lúc), đổi đường dẫn `agy` hoặc truyền thêm cờ `--model <tên-model>`. |

### Xem Log & So sánh Code (`Show Git Diff`) ở khung bên dưới:
- Click vào bất kỳ thẻ Agent nào trên bảng **Live Agent Squad** (Xanh dương = `RUNNING`, Vàng = `WAITING APPROVAL`, Xanh lá = `DONE`, Đỏ = `ERROR`) để xem:
  - **Tab `Timeline Log`:** Toàn bộ suy nghĩ thực tế (`Thinking snippet`), công cụ vừa gọi và kết quả theo thời gian thực.
  - **Tab `Modified Files (N)`:** Danh sách các file mà Agent đó vừa tạo hoặc chỉnh sửa:
    - **Click đơn (hoặc nút `Open File`):** Mở thẳng file đó trong Editor của Android Studio.
    - **Double-click (hoặc nút `Show Git Diff` / `Ctrl+D`):** Mở cửa sổ **Git Diff Xanh/Đỏ** của Android Studio để so sánh trực tiếp code trước và sau khi Agent sửa!

---

## 📋 6. Các mẫu Prompt thực chiến (Copy-Paste dùng ngay)

### Mẫu 1: Làm dự án mới từ PRD & Figma (Xóa UI mẫu của Base cũ)
*(Dùng ở **Tab 1** — Chọn file `PRD Document` + dán `Figma File URL`)*
```text
Xây dựng ứng dụng theo đúng tài liệu PRD và thiết kế Figma đính kèm dựa trên kiến trúc Base hiện có của dự án. Xóa bỏ các màn hình demo cũ trên MainActivity và thay bằng luồng màn hình mới trong PRD.
```

### Mẫu 2: Reskin dự án có sẵn theo Figma mới (Giữ nguyên 100% Logic & ViewModel)
*(Dùng ở **Tab 1** nếu Reskin cả app, hoặc **Tab 2** nếu Reskin từng màn hình — Không cần file PRD)*
```text
Reskin giao diện theo thiết kế Figma mới (cập nhật colors.xml, drawables/icons SVG, typography và XML/Compose layouts). Tuyệt đối giữ nguyên 100% các @+id/, click listeners, ViewModels, Repositories và logic nghiệp vụ hiện có. Chỉ điều phối dev-ui và test-agent.
```

### Mẫu 3: Merge nhánh Git & Tự động giải quyết Conflict + Kiểm tra Build
*(Dùng ở **Tab 1** — Để trống ô PRD và Figma)*
```text
Chạy `git status` và merge nhánh `<tên-nhánh-cần-merge>` vào nhánh hiện tại (hoặc giải quyết toàn bộ các file đang bị git merge conflict `<<<<<<<`). Giữ đầy đủ cả cập nhật giao diện lẫn logic ViewModel/Repository mà không làm mất tính năng. Sau khi sửa hết conflict, gọi test-agent chạy assembleDebug và unit tests để đảm bảo build xanh 100%.
```

---

## 🔧 7. Dành cho Developer muốn tự sửa & đóng gói lại Plugin từ mã nguồn

```bash
# Chạy thử Plugin trong cửa sổ IDE Sandbox:
./gradlew runIde

# Đóng gói lại file .zip mới (xuất ra tại build/distributions/):
./gradlew buildPlugin
```
