# CHƯƠNG 4: TRIỂN KHAI HỆ THỐNG

> **Ghi chú soạn thảo (xóa trước khi nộp):** mọi mô tả kỹ thuật dưới đây lấy từ mã nguồn thực tế của dự án. Những chỗ **[CHÈN ẢNH]** và **[ĐIỀN SỐ LIỆU]** là phần chỉ bạn có (ảnh chụp màn hình, kết quả chạy thật); không có số liệu thử nghiệm nào được tự bịa.

Chương này trình bày cách hệ thống ElearningJP được hiện thực hóa từ thiết kế ở các chương trước: kiến trúc tổng thể và kiến trúc chi tiết của Backend (4.1), quy trình triển khai thử nghiệm bằng container (4.2), kết quả giao diện theo từng nhóm người dùng (4.3), và công tác kiểm thử, đánh giá (4.4).

---

## 4.1. Sơ đồ kiến trúc hệ thống

### 4.1.1. Kiến trúc tổng thể

Hệ thống được xây dựng theo mô hình **client–server nhiều dịch vụ**, gồm ba ứng dụng độc lập (Frontend, Backend, AI Service) cùng hạ tầng dữ liệu (PostgreSQL, Redis). Việc tách AI Service khỏi Backend là chủ ý thiết kế: các tác vụ học máy (nhận dạng chữ Hán bằng mạng CNN, nhận dạng giọng nói, trích xuất đề thi từ PDF) cần thư viện Python (TensorFlow, faster-whisper) và tài nguyên tính toán khác hẳn một ứng dụng Java nghiệp vụ, nên được viết bằng FastAPI và có thể mở rộng, cập nhật mô hình mà không phải build lại Backend.

**Hình 4.1.** Sơ đồ kiến trúc tổng thể hệ thống ElearningJP — **[CHÈN ẢNH]** `docs/diagrams/kien-truc-he-thong.png`

**Bảng 4.1.** Các thành phần của hệ thống

| Thành phần | Công nghệ | Cổng | Vai trò |
| --- | --- | --- | --- |
| Frontend | React 19, TypeScript, Vite, Tailwind CSS v4, Ant Design 6, Zustand, TanStack Query, React Hook Form + Zod | 5173 | Ứng dụng web một trang (SPA) cho học viên, giáo viên và quản trị viên |
| Backend | Spring Boot 3.3.4, Java 21, Spring Security (JWT), Spring Data JPA, MapStruct, WebSocket (STOMP) | 8080 | Toàn bộ nghiệp vụ, xác thực/phân quyền, REST API, thông báo thời gian thực |
| AI Service | FastAPI, TensorFlow/Keras, KanjiVG, faster-whisper, Gemini (`google-genai`) | 8000 | Nhận dạng và chấm nét chữ Hán, gợi ý furigana, trích xuất đề thi JLPT từ PDF/âm thanh |
| CSDL quan hệ | PostgreSQL 16, Flyway | 5432 | Lưu dữ liệu nghiệp vụ; schema thay đổi hoàn toàn qua migration |
| Bộ nhớ đệm | Redis 7 | 6379 | Cache, danh sách đen JWT, giới hạn tần suất, Pub/Sub thông báo, khóa chỉnh sửa khóa học |
| Công cụ quản trị CSDL | Adminer | 8081 | Giao diện xem dữ liệu Postgres (môi trường phát triển) |

**Bảng 4.2.** Dịch vụ bên ngoài được tích hợp

| Dịch vụ | Mục đích | Nơi tích hợp |
| --- | --- | --- |
| Google Gemini | Sinh hội thoại luyện nói, dịch, TTS; trích xuất đề thi | `GeminiLlmClient`, `TranslationServiceImpl`, `TtsServiceImpl` (Backend); AI Service |
| Cloudinary | Lưu trữ ảnh, âm thanh, tệp đính kèm | `CloudinaryService` |
| SMTP (email) | Gửi email đặt lại mật khẩu | `EmailService` |
| Google OAuth 2.0 | Đăng nhập bằng tài khoản Google | `AuthService` (endpoint `/auth/google`) |
| Web Push (VAPID) | Thông báo đẩy ngoài trình duyệt | `WebPushService`, bảng `push_subscriptions` |
| payOS | Thanh toán gói Premium (webhook `/subscriptions/webhook`) | `SubscriptionService` |

**Luồng giao tiếp chính**

1. *Trình duyệt → Backend:* HTTPS/REST (JSON), mọi yêu cầu sau đăng nhập mang theo `Authorization: Bearer <JWT>`. Frontend dùng một lớp service (Axios) kèm interceptor tự gắn token và làm mới khi hết hạn.
2. *Trình duyệt ⇄ Backend (thời gian thực):* WebSocket với giao thức STOMP. Máy chủ đẩy thông báo tới từng người dùng qua đích `/user/queue/notifications`.
3. *Trình duyệt → AI Service:* Frontend gọi trực tiếp các endpoint nhận dạng/chấm nét (`/api/v1/predict`, `/predict-base64`, `/evaluate-strokes`) để giảm độ trễ khi người học đang viết.
4. *Backend → CSDL/Redis:* JPA/Hibernate qua JDBC tới PostgreSQL; Lettuce tới Redis.
5. *Backend → dịch vụ ngoài:* gọi Gemini, Cloudinary, SMTP, Web Push khi nghiệp vụ yêu cầu.

### 4.1.2. Kiến trúc Backend

Backend theo **kiến trúc phân tầng (layered architecture)** kết hợp **hướng sự kiện (event-driven)** cho các tác dụng phụ giữa các module. Gói gốc là `com.jp.elearningjp`.

**Hình 4.2.** Kiến trúc phân tầng của Backend — **[CHÈN ẢNH]** `docs/diagrams/kien-truc-backend.png`

**a) Tầng bảo mật**

Mọi yêu cầu đi qua chuỗi lọc của Spring Security (`SecurityConfig`). Một số endpoint công khai (đăng ký, đăng nhập, từ điển, danh mục khóa học…) được `permitAll`, còn lại bắt buộc xác thực (`anyRequest().authenticated()`). Token JWT được ký và kiểm tra bằng thư viện nimbus (`CustomJwtDecoder`); khi đăng xuất, mã định danh token (`jti`) được đưa vào **danh sách đen trong Redis** với thời gian sống (TTL) bằng thời gian còn lại của token, nên Redis tự xóa mà không cần tác vụ dọn dẹp. Quyền truy cập theo vai trò (STUDENT, TEACHER, ADMIN) được áp dụng bằng `@PreAuthorize`; theo quy ước của dự án, mọi endpoint ghi dữ liệu đều phải có chú thích này.

Các biện pháp chống lạm dụng:
- **Giới hạn tần suất** bằng Redis (`RateLimitService`): giới hạn số lần đăng ký theo IP mỗi giờ, đăng nhập và đăng nhập Google theo IP mỗi phút.
- **Khóa đăng nhập tạm thời** 15 phút khi nhập sai nhiều lần.
- **Token đặt lại mật khẩu** lưu ngắn hạn trong Redis (`PasswordResetTokenService`).
- Token có thể bị thu hồi hàng loạt theo người dùng (`UserTokenRevocationService`).

**b) Tầng Controller**

Các `@RestController` được nhóm theo module nghiệp vụ: `auth`, `user`, `admin`, `curriculum`, `study`, `srs`, `exam`, `dictionary`, `notebook`, `handwriting`, `speaking`, `progress`, `comment`, `notification`, `subscription`, `media`. Đường dẫn gốc là `/api/v1`. Mỗi endpoint được mô tả bằng `@Operation` để sinh tài liệu Swagger/OpenAPI. Controller chỉ làm nhiệm vụ nhận/kiểm tra dữ liệu vào, gọi Service và bọc kết quả trong `ApiResponse` thống nhất; không chứa nghiệp vụ.

**c) Tầng Service**

Đây là nơi chứa nghiệp vụ, đánh dấu `@Transactional` ở các thao tác ghi. Ở các module lớn, giao diện (interface) được tách khỏi hiện thực (`impl`). Một số service tiêu biểu:

| Module | Service chính | Nghiệp vụ |
| --- | --- | --- |
| Khóa học | `CourseService`, `LessonService`, `QuizService`, `EnrollmentService`, `CourseReviewService`, `LessonReviewService` | Soạn thảo – gửi duyệt – xuất bản khóa/bài học, ghi danh, tiến độ |
| Soạn thảo cộng tác | `CourseEditLockService`, `LessonDraftService`, `LessonAutosaveService` | Khóa chỉnh sửa (Redis), bản nháp, tự động lưu |
| SRS | `SrsService`, `Sm2Algorithm` | Ôn tập ngắt quãng theo SM-2 |
| Thi thử | `ExamService`, `ExamAttemptService`, `AdminExamService`, `ExamLeaderboardCacheService` | Dựng đề, làm bài, chấm điểm, xếp hạng |
| Gamification | `XpService`, `StreakService`, `DailyStatsService`, `LearnedItemService` | Điểm kinh nghiệm, chuỗi ngày học, thống kê |
| Luyện nói AI | `AiSpeakingService`, `LlmClient`, `PromptBuilderService`, `TtsService` | Hội thoại với mô hình ngôn ngữ, phát âm thanh |
| Sổ từ | `NotebookService`, `NotebookWordService`, `NotebookExportService` | Sổ từ cá nhân/cộng đồng, xuất tệp |
| Thông báo | `NotificationService`, `NotificationPublisher`, `WebPushService`, `BroadcastService` | Thông báo trong ứng dụng, đẩy, phát hàng loạt |
| Thanh toán | `SubscriptionService`, `DailyPracticeLimitService` | Gói Premium, hạn mức luyện tập của tài khoản miễn phí |

**d) Tầng Repository và Entity**

Truy cập dữ liệu bằng Spring Data JPA (JPQL, `Specification`, truy vấn native cho thống kê). Mô hình dữ liệu gồm hơn 80 entity chia theo nhóm: người dùng (`user`), nội dung học (`content`: từ vựng, nghĩa, chữ Hán, ngữ pháp, nét viết), chương trình học (`curriculum`: khóa, bài, mục, quiz, tiến độ, bản xuất bản), thi (`exam`), SRS (`srs`), sổ từ (`notebook`), luyện nói (`speaking`), gamification, bình luận (`comment`), thông báo và đăng ký gói (`subscription`).

Schema do **Flyway** quản lý với 68 migration (V1–V68), từ khởi tạo bảng, dữ liệu mẫu JLPT N5–N1 đến các tính năng bổ sung (quy trình duyệt khóa, bản chụp xuất bản, tự động lưu, gói Premium/payOS). `ddl-auto` được đặt `none` để tránh Hibernate tự thay đổi schema.

**e) DTO, MapStruct và xử lý lỗi**

Dữ liệu trao đổi với client là DTO (request/response) tách riêng khỏi entity, chuyển đổi bằng MapStruct. Dữ liệu đầu vào được kiểm tra bằng Jakarta Validation, và nội dung HTML do giáo viên/người dùng nhập được làm sạch bằng `HtmlSanitizerUtil` để chống XSS. `GlobalExceptionHandler` chuyển mọi `AppException` (kèm `ErrorCode`) thành phản hồi lỗi có cấu trúc, giúp Frontend hiển thị thông báo nhất quán.

**f) Cơ chế hướng sự kiện (Domain Event)**

Để các module không gọi chéo nhau, Backend dùng `ApplicationEventPublisher`. Ví dụ khi học viên hoàn thành bài học, `LessonCompletedGamificationListener` cộng XP, cập nhật streak và thống kê ngày; trong khi nhóm listener thông báo (`CourseReviewNotificationListener`, `CommentReplyNotificationListener`…) tạo thông báo khi có sự kiện duyệt khóa, trả lời bình luận, kiểm duyệt. Nhờ đó thêm tác dụng phụ mới chỉ cần thêm một listener mà không sửa luồng chính.

**g) Thông báo thời gian thực nhiều instance**

`NotificationPublisher` đưa thông báo lên kênh **Redis Pub/Sub**; `NotificationRedisSubscriber` ở mỗi instance Backend nhận và đẩy xuống đúng người dùng đang kết nối WebSocket qua `/user/queue/notifications`. Cách làm này giúp thông báo vẫn đến đúng người khi triển khai nhiều instance. `WebSocketAuthInterceptor` xác thực kết nối STOMP bằng JWT, và `WebSocketSessionExpiryEnforcer` (chạy mỗi 60 giây) ngắt các phiên có token đã hết hạn.

**h) Tác vụ định kỳ**

Các tác vụ `@Scheduled` được bảo vệ bởi **ShedLock** (khóa lưu trong PostgreSQL qua `JdbcTemplateLockProvider`) để khi chạy nhiều instance, mỗi tác vụ chỉ chạy một lần. Toàn bộ dùng múi giờ nghiệp vụ `Asia/Ho_Chi_Minh` (bean `Clock` ở `TimeConfig`).

**Bảng 4.3.** Các tác vụ định kỳ

| Thời điểm | Tác vụ |
| --- | --- |
| 03:00 hằng ngày | Lưu trữ (archive) thẻ SRS theo vòng đời (`SrsArchiveScheduler`) |
| 03:30 hằng ngày | Dọn các bản tự động lưu bài học cũ (`LessonAutosaveService`) |
| 00:00 hằng ngày | Xử lý gói đăng ký hết hạn (`SubscriptionService`) |
| 07:00 và 20:30 hằng ngày | Gửi thông báo nhắc học (`NotificationScheduler`) |
| Mỗi 5 phút | Nạp lại cấu hình ứng dụng (`AppConfigService`) |
| Mỗi 60 giây | Ngắt phiên WebSocket hết hạn |

**i) Vai trò của Redis**

Redis không chỉ là cache mà đảm nhiệm nhiều chức năng nền: cache từ điển (`DictionaryCacheService`), cache tiến độ và bảng xếp hạng (`ProgressCacheService`, `LeaderboardService`, `ExamLeaderboardCacheService`), danh sách đen JWT, giới hạn tần suất, hạn mức luyện tập mỗi ngày của tài khoản miễn phí (`DailyPracticeLimitService`), khóa chỉnh sửa khóa học, nhịp học (`StudyHeartbeatService`) và kênh Pub/Sub thông báo.

### 4.1.3. Kiến trúc AI Service

AI Service là ứng dụng FastAPI độc lập, cung cấp các nhóm endpoint:

| Nhóm | Endpoint | Chức năng |
| --- | --- | --- |
| Nhận dạng chữ Hán | `POST /api/v1/predict`, `/predict-base64` | Mạng CNN (Keras, 3170 lớp) trả về top-K chữ Hán dự đoán từ ảnh nét viết |
| Chấm nét | `POST /api/v1/evaluate-strokes` | So khớp nét người dùng vẽ với dữ liệu chuẩn KanjiVG (`StrokeEvaluator`) |
| Dữ liệu chữ Hán | `GET /api/v1/kanji-strokes/{character}`, `/kanji-list` | Trả thứ tự nét, danh sách chữ Hán |
| Furigana | `GET /api/v1/furigana/suggest` | Gợi ý cách đọc |
| Trích xuất đề thi | `/api/v1/ai/process-audio`, `/extract-pdf-images`, `/extract-section`, `/parse-answer-key`, `/extract-exam` | Biến tệp PDF, âm thanh đề JLPT và đáp án thành cấu trúc đề thi (Gemini, faster-whisper) |
| Kiểm tra sống | `GET /health` | Dùng cho giám sát |

### 4.1.4. Các luồng nghiệp vụ tiêu biểu

**Luồng 1 – Đăng nhập và truy cập có phân quyền**

```mermaid
sequenceDiagram
    participant U as Trình duyệt
    participant B as Backend
    participant R as Redis
    participant D as PostgreSQL
    U->>B: POST /auth/login (email, mật khẩu)
    B->>R: Kiểm tra giới hạn tần suất theo IP
    B->>D: Tìm người dùng, so khớp mật khẩu (BCrypt)
    B-->>U: Access token JWT (ký bằng khóa bí mật)
    U->>B: GET /api/v1/... (Authorization: Bearer)
    B->>R: Token có trong danh sách đen?
    B->>B: Kiểm tra chữ ký, hạn, @PreAuthorize theo vai trò
    B-->>U: Dữ liệu (hoặc 401/403)
    U->>B: POST /auth/logout
    B->>R: Thêm jti vào blacklist (TTL = thời gian còn lại)
```

**Luồng 2 – Ôn tập SRS (SM-2)**

Học viên lấy danh sách thẻ đến hạn (`GET /srs/due`), ôn từng thẻ và gửi mức đánh giá (`POST /srs/review`). `Sm2Algorithm` tính lại khoảng cách ôn và hệ số dễ (EF) theo bốn mức:

| Mức | Quy tắc |
| --- | --- |
| AGAIN | Khoảng cách = 0 (hiện lại trong phiên), số lần lặp về 0, EF − 0,20 |
| HARD | Thẻ đang học: giữ lại trong phiên; ngược lại khoảng cách = max(×1,2; +1 ngày), EF − 0,14 |
| GOOD | 1 ngày → 6 ngày → khoảng cách × EF, EF giữ nguyên |
| EASY | 3 ngày → 8 ngày → khoảng cách × EF × 1,3, EF + 0,10 |

EF mặc định 2,50 và nằm trong khoảng [1,30; 3,50]; khoảng cách có trần để không hẹn ôn sau nhiều năm. Trạng thái thẻ (đang học, đã thuộc…) được suy ra từ khoảng cách. Mỗi lượt ôn ghi vào `SrsReviewLog` để phục vụ thống kê và dự báo (`/srs/stats`, `/srs/forecast`).

**Luồng 3 – Thi thử JLPT**

```mermaid
sequenceDiagram
    participant U as Học viên
    participant B as Backend
    participant D as PostgreSQL
    U->>B: POST /exams/{id}/start
    B->>D: Tạo ExamAttempt, chốt phiên bản đề đã xuất bản
    B-->>U: Đề thi (không kèm đáp án đúng)
    loop Trong lúc làm bài
        U->>B: PUT /exam-attempts/{id}/answers
        B->>D: Lưu StudentAnswer
    end
    U->>B: POST /exam-attempts/{id}/submit
    B->>D: Chấm điểm theo nhóm điểm, lưu kết quả
    B-->>U: Điểm, kết quả; đáp án đúng chỉ lộ ở bước xem lại
```

Để chống gian lận, trường `isCorrect` của đáp án không bao giờ gửi cho client trước khi nộp bài. Đề thi có cơ chế **bản chụp xuất bản (snapshot)** nên thay đổi đề sau khi đã xuất bản không làm sai lệch các lượt thi đang diễn ra, và hỗ trợ khôi phục phiên bản (`/rollback`) và chấm lại (`/regrade`).

**Luồng 4 – Luyện nói với AI**

Học viên chọn kịch bản (hoặc nói tự do), Backend dựng lời nhắc (`PromptBuilderService`) từ kịch bản và lịch sử hội thoại rồi gọi Gemini qua `LlmClient`. Phản hồi được **truyền dần theo Server-Sent Events** (`POST /ai-speaking/.../messages`, kiểu `text/event-stream`) để chữ hiện dần như đang trò chuyện; có endpoint đồng bộ `/messages/sync` dự phòng. Âm thanh trả lời lấy từ `TtsService`. Hạn mức dùng AI mỗi ngày được theo dõi qua `AiUsage`.

**Luồng 5 – Viết chữ Hán**

Người học viết bằng chuột/cảm ứng hoặc **viết trên không** (nhận diện bàn tay qua webcam bằng MediaPipe, chạy hoàn toàn ở trình duyệt). Ảnh nét chữ được gửi tới AI Service để nhận dạng (CNN) và chấm từng nét so với KanjiVG. Kết quả luyện tập được ghi lại ở Backend (`POST /handwriting/practice-logs`) để thống kê và cộng vào tiến độ.

**Luồng 6 – Quy trình duyệt nội dung khóa học**

Giáo viên soạn khóa/bài ở dạng nháp (có tự động lưu và khóa chỉnh sửa tránh ghi đè nhau), gửi duyệt; quản trị viên xem xét, bình luận và phê duyệt. Khi xuất bản, hệ thống tạo **bản chụp nội dung đã xuất bản** (`CoursePublishedVersion`) để học viên luôn học bản ổn định trong khi giáo viên tiếp tục chỉnh bản nháp. Các sự kiện duyệt phát sinh thông báo cho giáo viên.

---

## 4.2. Triển khai hệ thống thử nghiệm

### 4.2.1. Mô hình triển khai

Hệ thống được đóng gói bằng **Docker Compose**. Bốn container cùng nằm trong mạng `elearning-network` và nói chuyện với nhau bằng tên dịch vụ (`postgres`, `redis`), không dùng `localhost`:

| Container | Image | Ghi chú |
| --- | --- | --- |
| `elearning_postgres` | `postgres:16-alpine` | Volume `postgres_data`; healthcheck `pg_isready`; múi giờ `Asia/Ho_Chi_Minh` |
| `elearning_redis` | `redis:7-alpine` | Volume `redis_data`; healthcheck `redis-cli ping` |
| `elearning_backend` | Build từ `Dockerfile` của Backend | Cổng 8080; chỉ khởi động sau khi Postgres và Redis sẵn sàng |
| Adminer | Adminer | Cổng 8081, xem dữ liệu Postgres |

Frontend (Vite) và AI Service (Uvicorn) chạy riêng trên máy phát triển ở cổng 5173 và 8000.

Toàn bộ thông tin bí mật (khóa ký JWT, tài khoản email, khóa Cloudinary, khóa Gemini, Google Client ID, mật khẩu Postgres) được đọc từ tệp `.env` và **không đưa vào mã nguồn**.

### 4.2.2. Môi trường thử nghiệm

| Hạng mục | Thông tin |
| --- | --- |
| Hệ điều hành phát triển | Windows 11 Pro |
| Nền tảng container | Docker, Docker Compose |
| Ngôn ngữ/runtime | JDK 21, Node.js, Python |
| Cấu hình phần cứng | **[ĐIỀN SỐ LIỆU]** CPU, RAM, ổ đĩa |
| Trình duyệt kiểm thử | **[ĐIỀN SỐ LIỆU]** (Chrome/Edge/Firefox + phiên bản) |

### 4.2.3. Các bước triển khai

**Bước 1 – Backend và hạ tầng dữ liệu**

```bash
cd BE/elearningJP
docker compose up -d --build            # build image và chạy toàn bộ stack
docker compose logs -f backend          # theo dõi log khởi động
```

Khi Backend khởi động lần đầu, Flyway tự áp dụng lần lượt 68 migration để tạo bảng và nạp dữ liệu mẫu (từ vựng, chữ Hán, ngữ pháp JLPT N5–N1, kịch bản luyện nói, đề thi mẫu). Có thể xác nhận trong log dòng báo số migration đã áp dụng. Sau khi sửa mã Backend phải build lại bằng `docker compose up -d --build backend` mới có hiệu lực. Dừng hệ thống bằng `docker compose down`; thêm `-v` sẽ xóa luôn dữ liệu Postgres/Redis.

**Bước 2 – AI Service**

```bash
cd AI
python -m uvicorn src.main:app --port 8000
```

Khi khởi động, dịch vụ nạp mô hình CNN, dữ liệu KanjiVG và các mô hình giọng nói. Kiểm tra bằng `GET /health`.

**Bước 3 – Frontend**

```bash
cd FE
npm run build        # kiểm tra kiểu TypeScript + đóng gói
npm run dev          # chạy ở cổng 5173
```

Frontend cần ba biến: `VITE_API_BASE_URL` (địa chỉ Backend), `VITE_AI_API_URL` (địa chỉ AI Service), `VITE_GOOGLE_CLIENT_ID`.

### 4.2.4. Kiểm tra sau triển khai

1. Mở Swagger tại `http://localhost:8080/swagger-ui.html`, gọi `POST /api/v1/auth/login`, lấy JWT rồi thử một endpoint cần xác thực.
2. Mở Adminer tại `http://localhost:8081`, kiểm tra các bảng đã được tạo và bảng `flyway_schema_history`.
3. Xem `docker compose logs backend` để chắc chắn không có lỗi kết nối Postgres/Redis hay lỗi migration.
4. Mở `http://localhost:5173`, đăng nhập lần lượt bằng ba vai trò và kiểm tra khả năng truy cập đúng khu vực của từng vai trò.
5. Gọi `GET http://localhost:8000/health` để xác nhận AI Service sẵn sàng.

**[CHÈN ẢNH]** Ảnh chụp `docker compose ps` (các container ở trạng thái healthy) — *Hình 4.3*; ảnh chụp Swagger — *Hình 4.4*.

---

## 4.3. Kết quả triển khai

Frontend phân quyền bằng `ProtectedRoute`: các trang học tập dành cho người đã đăng nhập; khu vực `/teacher` và `/admin` chỉ mở cho vai trò `TEACHER`/`ADMIN`; các trang thống kê, quản lý người dùng và duyệt khóa học chỉ dành riêng `ADMIN`. Giao diện dùng Tailwind CSS và Ant Design, có chế độ sáng/tối.

### 4.3.1. Giao diện dành cho Học viên

**a) Đăng ký, đăng nhập, khôi phục mật khẩu.** Học viên đăng ký bằng email hoặc đăng nhập bằng Google OAuth 2.0. Quên mật khẩu sẽ nhận liên kết đặt lại qua email (token lưu ngắn hạn, dùng một lần). — **[CHÈN ẢNH]** Hình 4.5

**b) Trang chủ.** Hiển thị tổng quan việc học: mục tiêu, chuỗi ngày học (streak), điểm XP và lối tắt tới các tính năng. — **[CHÈN ẢNH]** Hình 4.6

**c) Khóa học và bài học.** Học viên duyệt danh mục khóa theo cấp độ JLPT (N5–N1), xem chi tiết, ghi danh và học theo từng bài. Mỗi bài gồm nhiều mục (từ vựng, chữ Hán, ngữ pháp, luyện nói) và bài kiểm tra ngắn; tiến độ được lưu theo từng phần của bài. Học viên có thể bình luận, trả lời, thích/không thích dưới bài. — **[CHÈN ẢNH]** Hình 4.7–4.9

**d) Từ điển.** Tra từ vựng và chữ Hán với cách đọc, nghĩa, ví dụ, thành phần bộ thủ; dữ liệu được cache để phản hồi nhanh. — **[CHÈN ẢNH]** Hình 4.10

**e) Sổ từ (Notebook).** Tạo sổ từ cá nhân, chia nhóm, thêm từ/chữ Hán/ngữ pháp, chia sẻ bằng mã chia sẻ, khám phá sổ của cộng đồng, ôn tập và xuất ra tệp. Tài khoản miễn phí có hạn mức xuất mỗi ngày (10 từ), tài khoản Premium không giới hạn. — **[CHÈN ẢNH]** Hình 4.11–4.12

**f) Ôn tập SRS.** Bộ thẻ gồm các mục người học đã thêm; trong phiên ôn học viên chọn Again/Hard/Good/Easy và hệ thống tự lên lịch theo SM-2. Có thống kê và dự báo số thẻ đến hạn những ngày tới. — **[CHÈN ẢNH]** Hình 4.13–4.14

**g) Luyện viết chữ Hán.** Hai cách nhập: vẽ trên canvas hoặc viết trên không bằng webcam (nắm tay để xóa bảng). AI nhận dạng chữ và chấm từng nét. — **[CHÈN ẢNH]** Hình 4.15–4.16

**h) Thi thử JLPT.** Sảnh đề thi, phòng thi mô phỏng đề thật (chia phần, mondai, có đếm giờ, phần nghe), màn kết quả theo nhóm điểm, xem lại đáp án, lịch sử thi và bảng xếp hạng. — **[CHÈN ẢNH]** Hình 4.17–4.20

**i) Luyện nói với AI.** Chọn kịch bản theo cấp độ hoặc nói tự do; phản hồi của AI hiện dần theo thời gian thực, có furigana, bản dịch và giọng đọc. — **[CHÈN ẢNH]** Hình 4.21–4.22

**j) Tiến độ, mục tiêu, thông báo, hồ sơ, gói đăng ký.** Biểu đồ học tập theo ngày/tuần/tháng, đặt mục tiêu số từ mỗi tuần; trung tâm thông báo cập nhật tức thời qua WebSocket và Web Push; chỉnh sửa hồ sơ; trang giá và thanh toán gói Premium qua payOS. — **[CHÈN ẢNH]** Hình 4.23–4.26

### 4.3.2. Giao diện dành cho Giáo viên

**a) Quản lý khóa học.** Danh sách khóa do giáo viên phụ trách (một khóa có thể có nhiều giáo viên), tạo khóa mới, theo dõi trạng thái duyệt. — **[CHÈN ẢNH]** Hình 4.27

**b) Trình soạn khóa và bài học.** Soạn cấu trúc khóa (phần – bài), nội dung từng bài (từ vựng, chữ Hán, ngữ pháp, quiz, kịch bản luyện nói). Hệ thống tự động lưu bản nháp, khóa chỉnh sửa để hai người không ghi đè nhau và cho phép gửi duyệt kèm ghi chú. — **[CHÈN ẢNH]** Hình 4.28–4.30

**c) Quản lý học viên.** Xem danh sách học viên ghi danh và tiến độ học. — **[CHÈN ẢNH]** Hình 4.31

**d) Quản lý đề thi.** Tạo đề (kể cả nhập từ PDF/âm thanh nhờ AI trích xuất), xem trước đề theo cấu trúc JLPT, chỉnh câu hỏi, đoạn đọc, âm thanh, xuất bản/hủy xuất bản, nhân bản, chụp và khôi phục phiên bản. — **[CHÈN ẢNH]** Hình 4.32–4.34

**e) Kịch bản luyện nói.** Tạo, sửa, gán kịch bản hội thoại AI cho bài học. — **[CHÈN ẢNH]** Hình 4.35

**f) Kiểm duyệt bình luận.** Xem và xử lý bình luận bị báo cáo trong khóa của mình. — **[CHÈN ẢNH]** Hình 4.36

### 4.3.3. Giao diện dành cho Quản trị viên

**a) Bảng thống kê.** Số liệu tổng quan người dùng, khóa học, hoạt động học tập. — **[CHÈN ẢNH]** Hình 4.37

**b) Quản lý người dùng.** Tìm kiếm, xem chi tiết, phân quyền vai trò, khóa/mở khóa tài khoản. — **[CHÈN ẢNH]** Hình 4.38

**c) Duyệt khóa học và bài học.** Xem các yêu cầu gửi duyệt, so sánh thay đổi, bình luận và phê duyệt/từ chối; kết quả được thông báo tới giáo viên. — **[CHÈN ẢNH]** Hình 4.39–4.40

**d) Quản lý đề thi và kịch bản.** Quản trị toàn bộ đề thi, đặt đề Premium, chấm lại bài khi sửa đáp án; quản lý kịch bản hội thoại dùng chung. — **[CHÈN ẢNH]** Hình 4.41

**e) Kiểm duyệt bình luận.** Xử lý báo cáo, xóa bình luận vi phạm; người bị xử lý nhận thông báo. — **[CHÈN ẢNH]** Hình 4.42

**f) Thông báo hàng loạt (Broadcast).** Soạn và gửi thông báo tới nhóm người dùng theo thời gian thực và Web Push. — **[CHÈN ẢNH]** Hình 4.43

---

## 4.4. Kiểm thử và đánh giá

### 4.4.1. Chiến lược kiểm thử

**Bảng 4.4.** Các mức kiểm thử

| Mức | Công cụ | Phạm vi và cách chạy |
| --- | --- | --- |
| Đơn vị / tích hợp Backend | JUnit 5, Spring Boot Test, Mockito | 77 tệp test trong `BE/elearningJP/src/test`; chạy `./mvnw test` |
| Kiểm thử AI Service | pytest | `test_stroke_evaluator.py`, `test_pdf_and_audio.py`; chạy `python -m pytest AI/tests` |
| Kiểm tra kiểu và lint Frontend | TypeScript (`tsc -b`), oxlint | `npm run build`, `npm run lint` |
| Kiểm thử chức năng (hộp đen) | Swagger, trình duyệt | Các kịch bản theo từng vai trò ở 4.4.2 |
| Kiểm thử phân quyền/bảo mật | Swagger, trình duyệt | Truy cập trái quyền, token hết hạn/đăng xuất |

### 4.4.2. Kịch bản kiểm thử chức năng

**Bảng 4.5.** Kịch bản kiểm thử chức năng và kết quả (chạy ngày 30/11/2026 trên môi trường Docker cục bộ; "API thật" là gọi trực tiếp backend đang chạy, "kịch bản tự động" là test tích hợp trong `src/test/.../scenario`)

| STT | Chức năng | Điều kiện / Bước thực hiện | Kết quả mong đợi | Kết quả thực tế |
| --- | --- | --- | --- | --- |
| 1 | Đăng ký | Email hợp lệ, mật khẩu đủ mạnh | Tạo tài khoản, đăng nhập được | **Đạt** (API thật): đăng ký 200, đăng nhập 200 (khoảng 90 ms), gọi `/users/me` bằng token trả 200. |
| 2 | Đăng nhập sai nhiều lần | Nhập sai mật khẩu liên tiếp | Tài khoản bị khóa tạm 15 phút | **Đạt** (API thật): 5 lần sai đều trả 400 (mã 1005); lần thứ 6 dù nhập đúng mật khẩu vẫn bị từ chối 429 (mã 9002). |
| 3 | Giới hạn tần suất | Gửi quá nhiều yêu cầu đăng nhập/phút từ một IP | Bị từ chối tạm thời | **Đạt** (API thật): từ yêu cầu thứ 21 trong cùng một phút trả 429, khớp ngưỡng 20 lần/phút/IP cấu hình trong `AuthService`. |
| 4 | Đăng xuất | Dùng lại token sau khi đăng xuất | Bị từ chối (token trong blacklist) | **Đạt** (API thật): đăng xuất 200; dùng lại token trả 401 (mã 1009). |
| 5 | Phân quyền | Học viên mở `/admin/users` hoặc gọi API quản trị | Bị chặn (403 / chuyển hướng) | **Đạt** (API thật): học viên gọi `/admin/dashboard/overview` và `/admin/scenarios` nhận 403; không đăng nhập nhận 401. Ngoài ra khóa/mở khóa tài khoản, đổi vai trò thu hồi token cũ được kiểm chứng bằng kịch bản tự động. |
| 6 | Ghi danh và học bài | Ghi danh khóa, hoàn thành bài | Tiến độ cập nhật, cộng XP và streak | **Đạt một phần** (API thật + kịch bản tự động): ghi danh 201; bài có quiz chưa đạt điểm thì bấm hoàn thành bị từ chối 400 (mã 1402); làm quiz đạt 100% rồi hoàn thành thì tiến độ khóa 1/3 bài (33%), bấm hoàn thành lần hai không tính thêm. Tiến độ theo từ đã học, bảng xếp hạng được kiểm chứng ở kịch bản tự động `LearnToGamificationScenarioTest`. |
| 7 | SRS | Thêm thẻ, ôn với 4 mức đánh giá | Lịch ôn kế tiếp đúng quy tắc SM-2 | **Đạt** (API thật): thẻ mới ôn AGAIN giữ khoảng cách 0 ngày, hệ số dễ (EF) 2,5 → 2,3; HARD hạ EF còn 2,16; GOOD liên tiếp đưa khoảng cách 0 → 1 → 6 ngày; EASY nâng 6 → 17 ngày và EF 2,16 → 2,26. |
| 8 | Thi thử | Làm và nộp đề | Có điểm theo nhóm; đáp án đúng chỉ lộ sau khi nộp | **Đạt một phần, có lỗi bảo mật** (API thật): bắt đầu thi (khoảng 60 ms) không trả đáp án đúng; lưu đáp án và nộp bài chấm được điểm thô, điểm quy đổi 24/180; lấy kết quả khi chưa nộp không lộ điểm. **Lỗi:** `GET /exam-attempts/{id}/review` khi lượt thi còn `IN_PROGRESS` vẫn trả 200 kèm trường `correct` của từng đáp án và lời giải, tức lộ đáp án trước khi nộp. |
| 9 | Nhận dạng chữ Hán | Vẽ một chữ rõ ràng | Chữ đúng nằm trong top-K dự đoán | **Đạt** (AI Service thật, 100 chữ Hán N5–N3 chọn ngẫu nhiên, mỗi chữ thử 3 kiểu đầu vào): chữ đúng luôn nằm trong top-5; top-1 đạt 98–100% (chi tiết ở 4.4.4). |
| 10 | Chấm nét | Vẽ sai thứ tự nét | Báo nét sai/điểm thấp | **Đạt** (AI Service thật, 3 chữ `木`, `日`, `山`): viết đúng thứ tự cho 99,9–100 điểm; đảo thứ tự nét 1 và 2 còn 56,8–72,6 điểm; nét đầu vẽ ngược chiều còn 77,6–78,5 điểm; thiếu một nét còn 51,6–60 điểm kèm thông báo số nét chuẩn. |
| 11 | Luyện nói AI | Gửi tin nhắn trong kịch bản | Phản hồi truyền dần theo SSE, lưu lịch sử phiên | **Chưa kiểm thử thủ công** (cần khóa Gemini và microphone); mới có test đơn vị cho dịch thuật (`TranslationServiceTest`). |
| 12 | Hạn mức tài khoản miễn phí | Xuất quá 10 từ/ngày | Bị chặn, gợi ý nâng cấp | **Chưa kiểm thử thủ công**; logic hạn mức nằm ở `DailyPracticeLimitService`, chưa có test riêng. |
| 13 | Thanh toán Premium | Tạo đơn, hoàn tất qua payOS | Webhook kích hoạt gói | **Chưa kiểm thử** (phụ thuộc cổng thanh toán bên ngoài, cần môi trường sandbox payOS). |
| 14 | Soạn bài đồng thời | Hai giáo viên mở cùng bài | Cùng ghi vào một bản nháp, không ghi đè nhau; chủ phiên bấm Xong thì cả phiên kết thúc | **Đạt** (kịch bản tự động `CourseCoEditingScenarioTest`): hai người cùng sửa không bị chặn, thành viên hết hạn heartbeat bị đưa ra khỏi phiên, người kế tiếp làm chủ phiên, phần đã ghi vẫn còn. Thiết kế hiện tại là cùng sửa chung chứ không khóa độc quyền như mô tả ban đầu. |
| 15 | Duyệt khóa học | Giáo viên gửi duyệt, quản trị viên phê duyệt | Khóa xuất bản, giáo viên nhận thông báo | **Đạt** (kịch bản tự động `LessonReviewWorkflowScenarioTest`, `CoursePublishAndEditScenarioTest`): gửi duyệt, từ chối kèm lý do, rút yêu cầu, duyệt xong học viên thấy nội dung và giáo viên được báo. |
| 16 | Thông báo thời gian thực | Quản trị viên gửi broadcast | Học viên đang online nhận ngay | **Chưa kiểm thử thủ công** việc nhận qua WebSocket/Web Push; kịch bản tự động chỉ kiểm tra việc tạo thông báo. |
| 17 | Chống XSS | Nhập `<script>` vào nội dung bài/bình luận | Nội dung bị làm sạch, không thực thi | **Đạt một phần** (API thật): bình luận chứa `<script>` và `onerror` được lưu nguyên văn ở backend (không làm sạch). Giao diện hiển thị bình luận dưới dạng văn bản (React tự escape, không dùng `dangerouslySetInnerHTML` cho bình luận) nên mã không thực thi; nội dung bài học/đề thi do giáo viên soạn đi qua `HtmlSanitizerUtil`. |

**Tổng hợp:** 10 kịch bản đạt (1, 2, 3, 4, 5, 7, 9, 10, 14, 15), 3 kịch bản đạt một phần hoặc có lỗi (6, 8 lộ đáp án qua API xem lại khi chưa nộp, 17 backend lưu bình luận chưa làm sạch), 4 kịch bản chưa kiểm thử (11, 12, 13, 16).

### 4.4.3. Kết quả kiểm thử tự động

| Hạng mục | Kết quả |
| --- | --- |
| `./mvnw test` (Backend) | Tổng 636 test: 636 đạt, 0 thất bại, 0 lỗi, 0 bỏ qua (BUILD SUCCESS). Lần chạy đầu có 13 test không đạt do dữ liệu giả lập (mock) chưa cập nhật theo phụ thuộc mới của service (`SubscriptionService`, `UserSubscriptionRepository`), một test phụ thuộc mạng và một test có stub thừa; các test này đã được sửa và chạy lại. |
| `pytest AI/tests` | Tổng 15 test: 15 đạt (`test_stroke_evaluator.py` 10 test; `test_pdf_and_audio.py` 5 test), thời gian khoảng 1 phút 48 giây. Test `test_audio_fallback_slicer` đã được cập nhật theo hành vi hiện tại (trả về danh sách rỗng khi không trích xuất được câu hỏi). |
| `npm run build` (Frontend) | Thành công (`tsc -b` và `vite build`, 0 lỗi kiểu), Vite báo build xong sau khoảng 42 giây. |
| `npm run lint` (Frontend) | oxlint: 0 lỗi, 137 cảnh báo (chủ yếu `set-state-in-effect`, biến `catch` không dùng, `exhaustive-deps`). |

### 4.4.4. Đánh giá

**Hiệu năng.** Đo trên máy phát triển (Windows 11, backend chạy trong Docker, PostgreSQL và Redis cùng máy, một người dùng), mỗi API gọi 30 lần liên tiếp:

**Bảng 4.6.** Thời gian phản hồi API Backend (ms)

| API | Trung bình | Trung vị | P95 |
| --- | --- | --- | --- |
| `GET /users/me` | 29 | 25 | 42 |
| `GET /progress/summary` | 32 | 32 | 43 |
| `GET /srs/due` (danh sách thẻ đến hạn) | 32 | 29 | 50 |
| `GET /courses` | 38 | 32 | 56 |
| `POST /exams/1/attempts` (bắt đầu thi) | 42 | 38 | 62 |
| `GET /exams` | 61 | 51 | 92 |
| `POST /auth/login` (băm BCrypt) | khoảng 80–95 | — | — |

Các API đọc chính đều dưới 100 ms ở mức P95. Với AI Service (chạy trực tiếp bằng uvicorn, CPU), nhận dạng một chữ Hán mất trung bình khoảng 260 ms (trung vị 220 ms, P95 466 ms; đo 30 lần qua `127.0.0.1`, lúc đó máy còn đang chạy một tiến trình đo khác nên số có thể cao hơn thực tế), chấm nét một chữ khoảng vài chục mili giây tính ở phía xử lý. Lưu ý: gọi AI Service bằng tên `localhost` trên Windows bị chậm thêm khoảng 2 giây do trình khách thử IPv6 trước, nên cấu hình `VITE_AI_API_URL` và các lệnh gọi giữa dịch vụ nên dùng `127.0.0.1`. Thời gian tới ký tự đầu tiên của phản hồi luyện nói chưa đo vì phụ thuộc Gemini.

**Độ chính xác nhận dạng.** Bộ thử gồm 100 chữ Hán N5–N3 chọn ngẫu nhiên từ cơ sở dữ liệu (đều nằm trong 3170 nhãn của mô hình), mỗi chữ thử ba kiểu đầu vào, nên tổng 300 lượt nhận dạng qua endpoint `/api/v1/predict`:

**Bảng 4.7.** Độ chính xác nhận dạng chữ Hán

| Kiểu đầu vào | Số mẫu | Top-1 | Top-5 |
| --- | --- | --- | --- |
| A. Nét chuẩn KanjiVG vẽ lại lên canvas nền đen, nét trắng, không nhiễu | 100 | 100% | 100% |
| B. Như A nhưng thêm nhiễu: xoay ±6°, co 80–100%, dịch ±12 px, nét dày 7–14 px, điểm lệch ngẫu nhiên | 100 | 100% | 100% |
| C. Chữ in từ phông Yu Gothic | 100 | 98% | 100% |

Cần đọc kết quả này một cách thận trọng: các mẫu A và B được tạo tự động từ dữ liệu nét chuẩn nên **không phải chữ viết tay thật**, và mô hình được huấn luyện trên ETL9G nên bộ thử này dễ hơn chữ viết tay của người học; con số 100% không nên hiểu là độ chính xác ngoài thực tế. Việc đánh giá trên chữ viết tay thật của người dùng (số mẫu đủ lớn, nhiều người viết) vẫn cần làm thêm. Tệp `AI/data/benchmark_report.json` có sẵn trong kho mã (top-1 0%) thuộc mô hình cũ 3036 lớp, không phản ánh mô hình hiện tại nên không dùng ở đây.

**Ưu điểm đạt được.**
- Đáp ứng đủ các chức năng chính: học theo khóa có kiểm duyệt, ôn tập SRS, thi thử JLPT, luyện viết chữ Hán với AI, luyện nói với AI, bình luận, thông báo thời gian thực.
- Kiến trúc tách lớp rõ, các module giao tiếp qua sự kiện nên dễ mở rộng.
- Bảo mật nhiều lớp: JWT có thu hồi, phân quyền theo vai trò, giới hạn tần suất, ẩn đáp án trước khi nộp, làm sạch HTML.
- Triển khai lặp lại được nhờ Docker Compose và schema do Flyway quản lý.

**Hạn chế.**
- Nhận dạng chữ Hán chưa được đánh giá trên chữ viết tay thật với số mẫu lớn; bộ thử hiện tại là mẫu tổng hợp nên độ chính xác ngoài thực tế có thể thấp hơn, đặc biệt với chữ nhiều nét hoặc nét lệch nhiều.
- Luyện nói và dịch phụ thuộc dịch vụ Gemini bên ngoài (độ trễ, hạn mức, chi phí).
- Frontend và AI Service chưa đóng gói trong Compose chung; mới thử nghiệm quy mô nhỏ, chưa kiểm thử tải lớn.
- Phát hiện khi tự kiểm thử: API xem lại bài thi (`GET /exam-attempts/{id}/review`) trả đáp án đúng và lời giải cả khi lượt thi chưa nộp, vi phạm nguyên tắc chỉ lộ đáp án sau khi nộp; cần thêm kiểm tra trạng thái lượt thi.
- Backend lưu nguyên văn bình luận chứa thẻ HTML (`<script>`, `onerror`); hiện chỉ an toàn nhờ giao diện hiển thị dạng văn bản, nên nên làm sạch ngay ở backend.
- Tham số sai kiểu hoặc thiếu ở một số API (ví dụ `/admin/broadcasts/recipient-count`) trả 500 thay vì 400.
- Chưa kiểm thử thủ công luyện nói AI, thanh toán payOS, hạn mức từ/ngày của tài khoản miễn phí và việc nhận thông báo thời gian thực.
- Phép đo hiệu năng chỉ trên một máy, một người dùng, chưa chạy tải đồng thời.

**Hướng khắc phục.** Đưa Frontend và AI Service vào Compose; thêm kiểm thử tải; bổ sung dữ liệu huấn luyện chữ viết tay; cache kết quả Gemini cho nội dung lặp lại.

---

## 4.5. Kết chương

Chương 4 đã trình bày hệ thống ElearningJP ở mức triển khai: kiến trúc ba dịch vụ cùng hạ tầng PostgreSQL và Redis, kiến trúc phân tầng kết hợp hướng sự kiện của Backend, các luồng nghiệp vụ trọng tâm (xác thực, SRS, thi thử, luyện nói, luyện viết, duyệt nội dung), quy trình triển khai bằng Docker Compose, kết quả giao diện cho học viên, giáo viên và quản trị viên, cùng phương pháp kiểm thử và đánh giá. Kết quả cho thấy hệ thống đáp ứng các yêu cầu đề ra; những hạn chế còn lại sẽ được tổng hợp cùng hướng phát triển ở phần kết luận.
