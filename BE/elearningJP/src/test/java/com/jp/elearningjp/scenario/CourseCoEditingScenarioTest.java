package com.jp.elearningjp.scenario;

import com.jp.elearningjp.dto.request.curriculum.CourseCreateRequest;
import com.jp.elearningjp.dto.request.curriculum.CourseUpdateRequest;
import com.jp.elearningjp.dto.request.curriculum.LessonCreateRequest;
import com.jp.elearningjp.dto.request.curriculum.LessonReviewSubmitRequest;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.service.curriculum.CourseEditLockService;
import com.jp.elearningjp.service.curriculum.CourseEditLockService.LockInfo;
import com.jp.elearningjp.service.curriculum.CourseReviewService;
import com.jp.elearningjp.service.curriculum.CourseService;
import com.jp.elearningjp.service.curriculum.CourseTeacherService;
import com.jp.elearningjp.service.curriculum.LessonReviewService;
import com.jp.elearningjp.service.curriculum.LessonService;
import com.jp.elearningjp.service.curriculum.SectionService;
import com.jp.elearningjp.shared.enums.DraftKind;
import com.jp.elearningjp.shared.enums.JlptLevel;
import com.jp.elearningjp.shared.enums.LessonSectionType;
import com.jp.elearningjp.shared.event.curriculum.CourseContentChangedEvent;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Scenario B3 — nhiều người cùng sửa một khóa học (phiên sửa theo phía, V65; theo PR #91 không còn khóa độc quyền
 * và không còn tiếp quản — người vào sau luôn được vào, không ai bị từ chối vì "người khác đang sửa").
 *
 * <pre>
 * - Cùng phía (ADMIN hoặc giáo viên) vào cùng phiên và cùng ghi vào một bản nháp; hai phía độc lập nhau
 * - Người vào sớm nhất là chủ phiên: chủ bấm "Xong" → cả phiên kết thúc, người cùng sửa bị đẩy ra;
 *   người khác bấm "Xong" chỉ rời phiên
 * - Hết hạn (không heartbeat) → người đó ra khỏi phiên, người kế tiếp thành chủ phiên
 * - Phần đã ghi vẫn nằm trong bản nháp dù phiên đã kết thúc
 * - Có bài chờ duyệt thì ADMIN không sửa được, giáo viên vẫn gửi duyệt giữa phiên của ADMIN
 * </pre>
 *
 * Phiên sống trên Redis thật, ghi nội dung đi qua service thật (kiểm tra phiên ở mọi thao tác ghi) và mỗi lần vào /
 * rời phiên phát tín hiệu realtime. Cần Docker.
 */
@RecordApplicationEvents
class CourseCoEditingScenarioTest extends ScenarioTestBase {

    @Autowired CourseService courseService;
    @Autowired LessonService lessonService;
    @Autowired SectionService sectionService;
    @Autowired CourseReviewService courseReviewService;
    @Autowired CourseTeacherService courseTeacherService;
    @Autowired CourseEditLockService lockService;
    @Autowired LessonReviewService lessonReviewService;
    @Autowired StringRedisTemplate redis;
    @Autowired ApplicationEvents events;

    @Test
    @DisplayName("ADMIN cùng sửa: cả hai ghi vào cùng bản nháp; người khác rời thì chỉ mình họ ra; chủ phiên xong thì cả phiên kết thúc, phần đã ghi vẫn còn")
    void adminsCoEditAndOwnerFinishingEndsTheSession() {
        Course c = setUp();
        long adminB = createAdmin("admin-b");

        // 1. A vào trước (chủ phiên), B vào sau → cùng sửa; phía giáo viên không bị ảnh hưởng
        loginAsAdmin(c.adminA());
        lockService.acquire(c.courseId());
        lessonService.createLesson(c.courseId(), lesson("Bài của A"));
        loginAsAdmin(adminB);
        lockService.acquire(c.courseId());
        lessonService.createLesson(c.courseId(), lesson("Bài của B"));
        assertThat(holderIds(DraftKind.ADMIN, c.courseId())).containsExactly(c.adminA(), adminB);
        assertThat(holderIds(DraftKind.TEACHER, c.courseId())).isEmpty();
        assertThat(lockSignals(c.courseId())).isGreaterThanOrEqualTo(2); // mỗi lần vào phiên đều báo realtime

        // 2. B (không phải chủ phiên) bấm Xong → chỉ B ra; A vẫn ghi được, B ghi bị từ chối
        lockService.release(c.courseId());
        assertThat(holderIds(DraftKind.ADMIN, c.courseId())).containsExactly(c.adminA());
        assertErrorCode(() -> lessonService.createLesson(c.courseId(), lesson("B ghi sau khi ra")),
                ErrorCode.COURSE_EDIT_SESSION_REQUIRED);
        loginAsAdmin(c.adminA());
        lessonService.createLesson(c.courseId(), lesson("Bài A tiếp"));

        // 3. B vào lại; A (chủ phiên) bấm Xong → cả phiên kết thúc, B bị đẩy ra theo
        loginAsAdmin(adminB);
        lockService.acquire(c.courseId());
        assertThat(holderIds(DraftKind.ADMIN, c.courseId())).containsExactly(c.adminA(), adminB);
        loginAsAdmin(c.adminA());
        lockService.release(c.courseId());
        assertThat(holderIds(DraftKind.ADMIN, c.courseId())).isEmpty();
        assertErrorCode(() -> lessonService.createLesson(c.courseId(), lesson("A ghi sau khi xong")),
                ErrorCode.COURSE_EDIT_SESSION_REQUIRED);
        loginAsAdmin(adminB);
        assertErrorCode(() -> lessonService.createLesson(c.courseId(), lesson("B ghi sau khi bị đẩy")),
                ErrorCode.COURSE_EDIT_SESSION_REQUIRED);

        // 4. Phần đã ghi vẫn nằm trong bản nháp (1 bài gốc + 3 bài vừa tạo) và được chốt khi lưu phiên bản
        assertThat(liveLessonTitles(c.courseId()))
                .containsExactly("Bài 1", "Bài của A", "Bài của B", "Bài A tiếp");
        courseReviewService.saveVersion(c.courseId());
        assertThat(publishedLessonCount(c.courseId())).isEqualTo(4);
    }

    @Test
    @DisplayName("Hết hạn không heartbeat: người đó ra khỏi phiên (ghi / heartbeat bị từ chối), người kế tiếp thành chủ phiên")
    void expiredMemberLeavesAndNextBecomesOwner() {
        Course c = setUp();
        long adminB = createAdmin("admin-het-han");
        loginAsAdmin(c.adminA());
        lockService.acquire(c.courseId());
        loginAsAdmin(adminB);
        lockService.acquire(c.courseId());
        assertThat(holderIds(DraftKind.ADMIN, c.courseId())).containsExactly(c.adminA(), adminB);

        // A (chủ phiên) mất mạng: hạn của A trôi qua
        expire(DraftKind.ADMIN, c.courseId(), c.adminA());

        assertThat(holderIds(DraftKind.ADMIN, c.courseId())).containsExactly(adminB);
        loginAsAdmin(c.adminA());
        assertErrorCode(() -> lockService.heartbeat(c.courseId()), ErrorCode.COURSE_EDIT_SESSION_REQUIRED);
        assertErrorCode(() -> lessonService.createLesson(c.courseId(), lesson("A ghi khi đã hết hạn")),
                ErrorCode.COURSE_EDIT_SESSION_REQUIRED);

        // B giờ là chủ phiên: heartbeat được, và B bấm Xong thì phiên kết thúc
        loginAsAdmin(adminB);
        lockService.heartbeat(c.courseId());
        lessonService.createLesson(c.courseId(), lesson("B tiếp tục sửa"));
        lockService.release(c.courseId());
        assertThat(holderIds(DraftKind.ADMIN, c.courseId())).isEmpty();
    }

    @Test
    @DisplayName("Hai phía độc lập; giáo viên cùng sửa; bài chờ duyệt chặn ADMIN sửa nhưng không chặn giáo viên gửi duyệt; duyệt xong ADMIN sửa lại được")
    void sidesAreIndependentAndPendingReviewBlocksAdmins() {
        Course c = setUp();
        long adminB = createAdmin("admin-bi-chan");
        long strangerTeacher = createTeacher("giao-vien-la");

        // 1. ADMIN A và hai giáo viên được giao cùng vào phiên — mỗi phía một phiên riêng
        loginAsAdmin(c.adminA());
        lockService.acquire(c.courseId());
        loginAsTeacher(c.teacher1());
        lockService.acquire(c.courseId());
        sectionService.createSection(c.lessonId(), LessonSectionType.VOCABULARY, "GV1 thêm", null);
        loginAsTeacher(c.teacher2());
        lockService.acquire(c.courseId());
        sectionService.createSection(c.lessonId(), LessonSectionType.GRAMMAR, "GV2 thêm", null);
        assertThat(holderIds(DraftKind.TEACHER, c.courseId())).containsExactly(c.teacher1(), c.teacher2());
        assertThat(holderIds(DraftKind.ADMIN, c.courseId())).containsExactly(c.adminA());

        // 2. Giáo viên không được giao thì không vào phiên được
        loginAsTeacher(strangerTeacher);
        assertErrorCode(() -> lockService.acquire(c.courseId()), ErrorCode.FORBIDDEN_COURSE_ACCESS);

        // 3. Giáo viên 2 (không cần giữ phiên để gửi duyệt) gửi bài lên duyệt giữa phiên sửa của ADMIN A
        loginAsTeacher(c.teacher2());
        long requestId = lessonReviewService.submit(c.courseId(),
                List.of(LessonReviewSubmitRequest.Item.builder().lessonId(c.lessonId())
                        .draftRevision(teacherDraftRevision(c.lessonId())).build()), null)
                .getResults().get(0).getRequestId();

        // 4. Còn bài chờ duyệt: ADMIN A không ghi tiếp được, ADMIN B không vào phiên được
        loginAsAdmin(c.adminA());
        assertErrorCode(() -> lessonService.createLesson(c.courseId(), lesson("A ghi khi có bài chờ")),
                ErrorCode.COURSE_EDIT_BLOCKED_BY_PENDING);
        loginAsAdmin(adminB);
        assertErrorCode(() -> lockService.acquire(c.courseId()), ErrorCode.COURSE_EDIT_BLOCKED_BY_PENDING);

        // 5. ADMIN từ chối → hết chờ duyệt: ADMIN B vào được, ADMIN A ghi lại được
        lessonReviewService.reject(requestId, "Cần sửa thêm");
        lockService.acquire(c.courseId());
        assertThat(holderIds(DraftKind.ADMIN, c.courseId())).containsExactly(c.adminA(), adminB);
        loginAsAdmin(c.adminA());
        assertThat(lessonService.createLesson(c.courseId(), lesson("A ghi lại")).getId()).isNotNull();
    }

    @Test
    @DisplayName("Hai giáo viên cùng sửa: người vào sau không bị chặn (không có tiếp quản), cùng ghi vào một nháp; chủ phiên xong thì cả hai ra, phần đã ghi còn")
    void twoTeachersCoEditWithoutExclusiveLock() {
        Course c = setUp();

        // 1. Giáo viên 1 vào trước (chủ phiên); giáo viên 2 vào sau KHÔNG bị chặn, cả hai cùng thêm phần vào nháp giáo viên
        loginAsTeacher(c.teacher1());
        lockService.acquire(c.courseId());
        sectionService.createSection(c.lessonId(), LessonSectionType.VOCABULARY, "GV1 thêm", null);
        loginAsTeacher(c.teacher2());
        assertThat(lockService.acquire(c.courseId()).userId()).isEqualTo(c.teacher2());
        sectionService.createSection(c.lessonId(), LessonSectionType.GRAMMAR, "GV2 thêm", null);

        // Ai trong phiên cũng thấy đủ danh sách người cùng sửa, chủ phiên đứng đầu
        assertThat(lockService.readForCurrentUser(c.courseId())).extracting(LockInfo::userId)
                .containsExactly(c.teacher1(), c.teacher2());
        assertThat(teacherDraftSectionTitles(c.lessonId())).containsExactly("GV1 thêm", "GV2 thêm");
        assertThat(holderIds(DraftKind.ADMIN, c.courseId())).isEmpty(); // phía ADMIN không bị ảnh hưởng

        // 2. Giáo viên 2 (không phải chủ phiên) xong → chỉ mình họ ra; giáo viên 1 vẫn ghi tiếp được
        lockService.release(c.courseId());
        assertThat(holderIds(DraftKind.TEACHER, c.courseId())).containsExactly(c.teacher1());
        assertErrorCode(() -> sectionService.createSection(c.lessonId(), LessonSectionType.VOCABULARY, "GV2 ghi sau khi ra", null),
                ErrorCode.COURSE_EDIT_SESSION_REQUIRED);
        loginAsTeacher(c.teacher1());
        sectionService.createSection(c.lessonId(), LessonSectionType.VOCABULARY, "GV1 thêm nữa", null);

        // 3. Giáo viên 2 vào lại; giáo viên 1 (chủ phiên) xong → cả hai ra, không ai ghi được, phần đã ghi vẫn còn
        loginAsTeacher(c.teacher2());
        lockService.acquire(c.courseId());
        loginAsTeacher(c.teacher1());
        lockService.release(c.courseId());
        assertThat(holderIds(DraftKind.TEACHER, c.courseId())).isEmpty();
        assertErrorCode(() -> sectionService.createSection(c.lessonId(), LessonSectionType.VOCABULARY, "GV1 ghi sau khi xong", null),
                ErrorCode.COURSE_EDIT_SESSION_REQUIRED);
        loginAsTeacher(c.teacher2());
        assertErrorCode(() -> sectionService.createSection(c.lessonId(), LessonSectionType.VOCABULARY, "GV2 ghi sau khi bị đẩy", null),
                ErrorCode.COURSE_EDIT_SESSION_REQUIRED);
        assertThat(teacherDraftSectionTitles(c.lessonId())).containsExactly("GV1 thêm", "GV2 thêm", "GV1 thêm nữa");
    }

    @Test
    @DisplayName("Sửa thông tin khóa phát tín hiệu COURSE_INFO cho người đang sửa; vào / rời phiên chỉ phát LOCK, không phát tín hiệu nội dung đổi")
    void courseInfoEditAndLockChangesEmitDistinctRealtimeSignals() {
        Course c = setUp();
        long adminB = createAdmin("admin-thong-tin");
        long infoSignalsBefore = signals(c.courseId(), CourseContentChangedEvent.Scope.COURSE_INFO);
        long lockSignalsBefore = signals(c.courseId(), CourseContentChangedEvent.Scope.LOCK);
        long draftSignalsBefore = signals(c.courseId(), CourseContentChangedEvent.Scope.DRAFT);

        // 1. Vào / rời phiên chỉ là tín hiệu LOCK
        loginAsAdmin(c.adminA());
        lockService.acquire(c.courseId());
        loginAsAdmin(adminB);
        lockService.acquire(c.courseId());
        lockService.release(c.courseId());
        assertThat(signals(c.courseId(), CourseContentChangedEvent.Scope.LOCK) - lockSignalsBefore).isEqualTo(3);
        assertThat(signals(c.courseId(), CourseContentChangedEvent.Scope.DRAFT)).isEqualTo(draftSignalsBefore);

        // 2. ADMIN B (đã rời phiên) vẫn lưu được thông tin khóa — có hiệu lực ngay, phát COURSE_INFO cho người đang sửa
        courseService.updateCourse(c.courseId(), CourseUpdateRequest.builder()
                .title("Tên khóa đã đổi").jlptLevel(JlptLevel.N5).isPremium(false).build()); // như form FE: luôn gửi isPremium
        assertThat(signals(c.courseId(), CourseContentChangedEvent.Scope.COURSE_INFO) - infoSignalsBefore).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT title FROM courses WHERE id = ?", String.class, c.courseId()))
                .isEqualTo("Tên khóa đã đổi");
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    private record Course(long adminA, long teacher1, long teacher2, long courseId, long lessonId) {
    }

    /**
     * Khóa đã xuất bản với 1 bài ("Bài 1") và hai giáo viên được giao; phiên sửa của ADMIN A đã đóng
     * (không ai đang trong phiên khi bắt đầu test).
     */
    private Course setUp() {
        long adminA = createAdmin("admin-a");
        long teacher1 = createTeacher("giao-vien-1");
        long teacher2 = createTeacher("giao-vien-2");
        loginAsAdmin(adminA);
        long courseId = courseService.createCourse(CourseCreateRequest.builder()
                .title("Khóa scenario cùng sửa " + System.nanoTime()).jlptLevel(JlptLevel.N5).published(false).build()).getId();
        lockService.acquire(courseId);
        long lessonId = lessonService.createLesson(courseId, lesson("Bài 1")).getId();
        courseReviewService.saveVersion(courseId);
        courseService.publishCourse(courseId, true);
        courseTeacherService.assignTeacher(courseId, teacher1);
        courseTeacherService.assignTeacher(courseId, teacher2);
        lockService.release(courseId);
        assertThat(holderIds(DraftKind.ADMIN, courseId)).isEmpty();
        return new Course(adminA, teacher1, teacher2, courseId, lessonId);
    }

    private static LessonCreateRequest lesson(String title) {
        return LessonCreateRequest.builder().title(title).build();
    }

    private static void assertErrorCode(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call)
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(expected);
    }

    /** Làm hạn của 1 người trong phiên trôi qua (mô phỏng mất mạng / đóng tab quá TTL). */
    private void expire(DraftKind kind, long courseId, long userId) {
        redis.opsForHash().put("course-edit-lock:" + kind.name() + ":" + courseId,
                "exp:" + userId, String.valueOf(Instant.now().minusSeconds(1).toEpochMilli()));
    }

    // ------------------------------------------------------------------ đọc kết quả

    /** Người đang trong phiên (chủ phiên đứng đầu), đọc thẳng từ Redis không phụ thuộc người đăng nhập. */
    private List<Long> holderIds(DraftKind kind, long courseId) {
        return lockService.holders(kind, courseId).stream().map(LockInfo::userId).toList();
    }

    private long lockSignals(long courseId) {
        return signals(courseId, CourseContentChangedEvent.Scope.LOCK);
    }

    private long signals(long courseId, CourseContentChangedEvent.Scope scope) {
        return events.stream(CourseContentChangedEvent.class)
                .filter(e -> e.getScope() == scope && e.getCourseId().equals(courseId))
                .count();
    }

    private List<String> teacherDraftSectionTitles(long lessonId) {
        return jdbc.queryForList("""
                SELECT s.title FROM lesson_sections s JOIN lesson_drafts d ON d.id = s.draft_id
                WHERE d.lesson_id = ? AND d.kind = 'TEACHER' AND d.status <> 'ARCHIVED' AND s.deleted = FALSE
                ORDER BY s.order_index""", String.class, lessonId);
    }

    private List<String> liveLessonTitles(long courseId) {
        return jdbc.queryForList(
                "SELECT title FROM lessons WHERE course_id = ? AND deleted = FALSE ORDER BY order_index", String.class, courseId);
    }

    private int publishedLessonCount(long courseId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM lessons WHERE course_id = ? AND deleted = FALSE AND in_published_version", Integer.class, courseId);
    }

    private long teacherDraftRevision(long lessonId) {
        return jdbc.queryForObject(
                "SELECT draft_revision FROM lesson_drafts WHERE lesson_id = ? AND kind = 'TEACHER' AND status <> 'ARCHIVED'",
                Long.class, lessonId);
    }
}
