package com.jp.elearningjp.service.curriculum;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jp.elearningjp.entity.curriculum.Course;
import com.jp.elearningjp.entity.user.User;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.repository.curriculum.CourseRepository;
import com.jp.elearningjp.shared.enums.DraftKind;
import com.jp.elearningjp.shared.event.curriculum.CourseContentChangedEvent;
import com.jp.elearningjp.repository.curriculum.CourseTeacherRepository;
import com.jp.elearningjp.repository.curriculum.LessonReviewRequestRepository;
import com.jp.elearningjp.shared.enums.CourseReviewStatus;
import com.jp.elearningjp.shared.util.CurrentUserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.connection.DataType;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Phiên sửa khóa học theo phía (V65, docs/lesson-review-design.md mục 8): lưu trong Redis, key theo
 * {@code (phía, khóa học)}.
 * <ul>
 *   <li>Giáo viên được giao dùng chung 1 phiên phía TEACHER; các ADMIN dùng chung 1 phiên phía ADMIN. Hai phía sửa
 *       hai bản nháp khác nhau nên không ảnh hưởng nhau.</li>
 *   <li>Nhiều người cùng phía được sửa cùng lúc ({@link #acquire}). Người vào sớm nhất là <b>chủ phiên</b>:
 *       chủ phiên bấm "Xong" ({@link #release}) → cả phiên kết thúc, người còn lại bị đẩy ra (lần ghi kế tiếp nhận
 *       {@code COURSE_EDIT_SESSION_REQUIRED}, FE nhận realtime LOCK và báo). Người khác bấm "Xong" chỉ rời phiên.</li>
 *   <li>Mỗi người sống {@link #TTL}, FE gửi {@link #heartbeat} để gia hạn; đóng tab / mất mạng thì tự hết
 *       (người kế tiếp thành chủ phiên).</li>
 *   <li>Mọi thao tác ghi nội dung khóa / bài ({@link #requireHeld}) phải đang ở trong phiên của phía mình.
 *       Gửi duyệt / rút yêu cầu không cần.</li>
 *   <li>ADMIN: khóa học còn bài chờ duyệt (hoặc cả khóa chờ duyệt) → không bắt đầu sửa / không ghi được
 *       ({@code COURSE_EDIT_BLOCKED_BY_PENDING}) — phải duyệt / từ chối hết trước.</li>
 *   <li>Redis lỗi: không ai bắt đầu / tiếp tục sửa được (không ghi khi không có phiên bảo vệ).</li>
 * </ul>
 * Dữ liệu: hash, field {@code <userId>} = {@link LockInfo} (JSON), field {@code exp:<userId>} = hạn (epoch ms).
 * Vào / rời phiên đẩy realtime ({@link CourseContentChangedEvent.Scope#LOCK}) để màn hình người khác tự cập nhật.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CourseEditLockService {

    static final String KEY_PREFIX = "course-edit-lock:";
    private static final String EXP_PREFIX = "exp:";
    /** Thời gian sống của mỗi người trong phiên; FE gia hạn mỗi 60 giây khi trang soạn mở. */
    public static final Duration TTL = Duration.ofMinutes(5);

    /** Gia hạn nếu người này còn trong phiên (chưa hết hạn, phiên chưa bị chủ phiên kết thúc). */
    private static final DefaultRedisScript<Long> EXPIRE_IF_MEMBER = new DefaultRedisScript<>("""
            if redis.call('TYPE', KEYS[1]).ok ~= 'hash' then return 0 end
            local exp = redis.call('HGET', KEYS[1], 'exp:' .. ARGV[1])
            if not exp or tonumber(exp) <= tonumber(ARGV[2]) then return 0 end
            redis.call('HSET', KEYS[1], 'exp:' .. ARGV[1], ARGV[3])
            redis.call('PEXPIRE', KEYS[1], ARGV[4])
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final CourseRepository courseRepository;
    private final CurrentUserService currentUserService;
    private final CourseTeacherRepository courseTeacherRepository;
    private final LessonReviewRequestRepository requestRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final Clock clock;

    /** Một người đang ở trong phiên sửa khóa học của 1 phía. */
    public record LockInfo(Long userId, String userName, Instant since) {
    }

    static String key(DraftKind kind, Long courseId) {
        return KEY_PREFIX + kind.name() + ":" + courseId;
    }

    /** Phía của người dùng hiện tại: ADMIN → nháp ADMIN, còn lại (giáo viên được giao) → nháp TEACHER. */
    public DraftKind currentKind() {
        return currentUserService.isAdmin() ? DraftKind.ADMIN : DraftKind.TEACHER;
    }

    // =========================================================
    // BẮT ĐẦU / GIA HẠN / KẾT THÚC
    // =========================================================

    /** Vào phiên sửa khóa học (người cùng phía đang sửa thì sửa cùng). Đã ở trong phiên → gia hạn, giữ nguyên {@code since}. */
    public LockInfo acquire(Long courseId) {
        Course course = findCourse(courseId);
        requireAssignedOrAdmin(course);
        DraftKind kind = currentKind();
        requireNoPendingReviews(course, kind);
        Long userId = currentUserService.getCurrentUserId();
        String key = key(kind, courseId);
        LockInfo mine;
        boolean joined;
        try {
            DataType type = redis.type(key);
            if (type != null && type != DataType.NONE && type != DataType.HASH) {
                redis.delete(key); // dữ liệu rác (định dạng cũ / hỏng) → bỏ, không để kẹt mãi
                log.warn("[COURSE_LOCK] Corrupted {} lock of course id={} removed", kind, courseId);
            }
            mine = holders(kind, courseId).stream()
                    .filter(h -> Objects.equals(h.userId(), userId)).findFirst().orElse(null);
            joined = mine == null;
            if (joined) {
                mine = new LockInfo(userId, currentDisplayName(), Instant.now(clock));
            }
            redis.opsForHash().putAll(key, Map.of(
                    String.valueOf(userId), write(mine),
                    EXP_PREFIX + userId, String.valueOf(clock.millis() + TTL.toMillis())));
            redis.expire(key, TTL);
        } catch (AppException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("[COURSE_LOCK] Redis unavailable while acquiring course id={}: {}", courseId, ex.getMessage());
            throw new AppException(ErrorCode.COURSE_EDIT_LOCK_UNAVAILABLE);
        }
        if (joined) {
            log.info("[COURSE_LOCK] User id={} started editing course id={} ({})", userId, courseId, kind);
            pushLockChanged(courseId, userId);
        }
        return mine;
    }

    /** FE gọi định kỳ khi trang soạn mở. Không còn trong phiên (hết hạn / chủ phiên đã xong) → {@code COURSE_EDIT_SESSION_REQUIRED}. */
    public void heartbeat(Long courseId) {
        requireAssignedOrAdmin(findCourse(courseId));
        Long userId = currentUserService.getCurrentUserId();
        long now = clock.millis();
        Long ok;
        try {
            ok = redis.execute(EXPIRE_IF_MEMBER, List.of(key(currentKind(), courseId)), String.valueOf(userId),
                    String.valueOf(now), String.valueOf(now + TTL.toMillis()), String.valueOf(TTL.toMillis()));
        } catch (Exception ex) {
            log.warn("[COURSE_LOCK] Redis unavailable on heartbeat course id={}: {}", courseId, ex.getMessage());
            throw new AppException(ErrorCode.COURSE_EDIT_LOCK_UNAVAILABLE);
        }
        if (ok == null || ok == 0L) {
            throw new AppException(ErrorCode.COURSE_EDIT_SESSION_REQUIRED);
        }
    }

    /**
     * "Xong" (phần đã ghi vẫn nằm trong bản nháp của phía mình). Chủ phiên → kết thúc cả phiên, người cùng sửa bị
     * đẩy ra; người khác → chỉ rời phiên. Không ở trong phiên → bỏ qua.
     */
    public void release(Long courseId) {
        Long userId = currentUserService.getCurrentUserId();
        DraftKind kind = currentKind();
        String key = key(kind, courseId);
        try {
            List<LockInfo> holders = holders(kind, courseId);
            if (holders.stream().noneMatch(h -> Objects.equals(h.userId(), userId))) {
                return;
            }
            // shortcut: đọc rồi xóa không nguyên tử — người vào đúng tích tắc chủ phiên bấm Xong cũng bị đẩy ra
            // (đúng ý "chủ phiên xong thì mọi người ra"), chuyển sang Lua nếu cần thứ tự chặt hơn
            if (Objects.equals(holders.get(0).userId(), userId)) {
                redis.delete(key);
                log.info("[COURSE_LOCK] Owner id={} finished editing course id={} ({}), {} co-editor(s) removed",
                        userId, courseId, kind, holders.size() - 1);
            } else {
                redis.opsForHash().delete(key, String.valueOf(userId), EXP_PREFIX + userId);
                log.info("[COURSE_LOCK] User id={} left editing course id={} ({})", userId, courseId, kind);
            }
            pushLockChanged(courseId, userId);
        } catch (Exception ex) {
            log.warn("[COURSE_LOCK] Redis unavailable while releasing course id={}: {}", courseId, ex.getMessage());
        }
    }

    // =========================================================
    // KIỂM TRA KHI GHI
    // =========================================================

    /**
     * Gọi trong mọi thao tác ghi nội dung khóa / bài: người dùng hiện tại phải đang ở trong phiên của phía mình,
     * không thì {@code COURSE_EDIT_SESSION_REQUIRED}.
     */
    public void requireHeld(Long courseId) {
        DraftKind kind = currentKind();
        // Giáo viên gửi duyệt không cần phiên → có thể gửi giữa phiên sửa của ADMIN; ADMIN phải xử lý xong mới ghi tiếp
        if (kind == DraftKind.ADMIN) {
            requireNoPendingReviews(findCourse(courseId), kind);
        }
        Long userId = currentUserService.getCurrentUserId();
        List<LockInfo> holders;
        try {
            holders = holders(kind, courseId);
        } catch (Exception ex) {
            log.warn("[COURSE_LOCK] Redis unavailable, write refused for course id={}", courseId);
            throw new AppException(ErrorCode.COURSE_EDIT_LOCK_UNAVAILABLE);
        }
        if (holders.stream().noneMatch(h -> Objects.equals(h.userId(), userId))) {
            throw new AppException(ErrorCode.COURSE_EDIT_SESSION_REQUIRED);
        }
    }

    // =========================================================
    // ĐỌC
    // =========================================================

    /** Người đang trong phiên của 1 phía, chủ phiên đứng đầu; lỗi Redis → ném lên (caller quyết định). */
    public List<LockInfo> holders(DraftKind kind, Long courseId) {
        String key = key(kind, courseId);
        DataType type = redis.type(key);
        if (type != DataType.HASH) {
            return List.of();
        }
        Map<Object, Object> raw = redis.opsForHash().entries(key);
        long now = clock.millis();
        List<LockInfo> result = new ArrayList<>();
        raw.forEach((field, value) -> {
            String f = field.toString();
            if (f.startsWith(EXP_PREFIX)) {
                return;
            }
            Object exp = raw.get(EXP_PREFIX + f);
            LockInfo info = parse(value.toString());
            if (info != null && exp != null && Long.parseLong(exp.toString()) > now) {
                result.add(info);
            }
        });
        result.sort(Comparator.comparing(LockInfo::since, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(LockInfo::userId));
        return result;
    }

    /** Phiên của phía người dùng hiện tại (để hiển thị). Lỗi Redis → trống. */
    public List<LockInfo> readForCurrentUser(Long courseId) {
        requireAssignedOrAdmin(findCourse(courseId));
        try {
            return holders(currentKind(), courseId);
        } catch (Exception ex) {
            log.warn("[COURSE_LOCK] Redis unavailable while reading lock of course id={}: {}", courseId, ex.getMessage());
            return List.of();
        }
    }

    // =========================================================
    // HELPERS
    // =========================================================

    /**
     * ADMIN chỉ sửa khi khóa học không còn gì chờ duyệt (bài chờ duyệt theo bài, hoặc cả khóa chờ duyệt) — chặn theo
     * khóa học. Lỗi kèm tên các bài cần xử lý. Giáo viên không bị chặn ở đây (nháp đã gửi tự khóa theo bài).
     */
    private void requireNoPendingReviews(Course course, DraftKind kind) {
        if (kind != DraftKind.ADMIN) {
            return;
        }
        List<String> pending = requestRepository.findPendingLessonTitles(course.getId());
        boolean coursePending = course.getReviewStatus() == CourseReviewStatus.PENDING_REVIEW;
        if (pending.isEmpty() && !coursePending) {
            return;
        }
        StringBuilder message = new StringBuilder("Khóa học còn ");
        if (!pending.isEmpty()) {
            message.append(pending.size()).append(" bài chờ duyệt (")
                    .append(String.join(", ", pending.stream().map(t -> "\"" + t + "\"")
                            .limit(5).toList()))
                    .append(pending.size() > 5 ? ", …" : "").append(')');
        }
        if (coursePending) {
            message.append(pending.isEmpty() ? "" : " và ").append("yêu cầu duyệt cả khóa");
        }
        message.append(" — hãy duyệt / từ chối hết trước khi sửa.");
        throw new AppException(ErrorCode.COURSE_EDIT_BLOCKED_BY_PENDING, message.toString());
    }

    /** ADMIN hoặc giáo viên được giao (không dùng CourseAccessGuard — guard phụ thuộc service này). */
    private void requireAssignedOrAdmin(Course course) {
        if (currentUserService.isAdmin()) {
            return;
        }
        Long userId = currentUserService.getCurrentUserId();
        if (userId == null || !courseTeacherRepository.existsByCourseIdAndTeacherId(course.getId(), userId)) {
            throw new AppException(ErrorCode.FORBIDDEN_COURSE_ACCESS);
        }
    }

    private Course findCourse(Long courseId) {
        return courseRepository.findByIdAndDeletedFalse(courseId)
                .orElseThrow(() -> new AppException(ErrorCode.COURSE_NOT_FOUND));
    }

    private void pushLockChanged(Long courseId, Long actorId) {
        // Không có giao dịch → listener chạy ngay (fallbackExecution); lỗi đẩy chỉ log trong listener
        eventPublisher.publishEvent(new CourseContentChangedEvent(
                this, courseId, CourseContentChangedEvent.Scope.LOCK, actorId));
    }

    private String currentDisplayName() {
        User user = currentUserService.getCurrentUserOrNull();
        if (user == null) return null;
        return user.getFullName() != null && !user.getFullName().isBlank() ? user.getFullName() : user.getEmail();
    }

    private String write(LockInfo lock) {
        try {
            return objectMapper.writeValueAsString(lock);
        } catch (JsonProcessingException e) {
            throw new AppException(ErrorCode.UNCAUGHT_EXCEPTION);
        }
    }

    /** Giá trị hỏng → null (bỏ qua người đó, tránh chặn mọi người vì dữ liệu rác). */
    private LockInfo parse(String raw) {
        try {
            LockInfo lock = objectMapper.readValue(raw, LockInfo.class);
            return lock.userId() != null ? lock : null;
        } catch (JsonProcessingException e) {
            log.warn("[COURSE_LOCK] Corrupted lock value ignored: {}", raw);
            return null;
        }
    }
}
