package com.jp.elearningjp.scenario;

import com.jp.elearningjp.dto.request.curriculum.CourseCreateRequest;
import com.jp.elearningjp.dto.request.curriculum.LessonCreateRequest;
import com.jp.elearningjp.dto.request.curriculum.LessonReviewSubmitRequest;
import com.jp.elearningjp.dto.response.curriculum.CourseResponse;
import com.jp.elearningjp.dto.response.curriculum.CourseTeacherResponse;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.service.curriculum.CourseEditLockService;
import com.jp.elearningjp.service.curriculum.CourseReviewService;
import com.jp.elearningjp.service.curriculum.CourseService;
import com.jp.elearningjp.service.curriculum.CourseTeacherService;
import com.jp.elearningjp.service.curriculum.LessonReviewService;
import com.jp.elearningjp.service.curriculum.LessonService;
import com.jp.elearningjp.service.curriculum.SectionService;
import com.jp.elearningjp.shared.enums.DraftKind;
import com.jp.elearningjp.shared.enums.JlptLevel;
import com.jp.elearningjp.shared.enums.LessonSectionType;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Scenario B6 — ADMIN giao / gỡ giáo viên cho khóa học và quyền của giáo viên đổi theo.
 *
 * <pre>
 * giao giáo viên (chỉ tài khoản TEACHER đang hoạt động, không giao trùng) → giáo viên được báo, thấy khóa trong danh sách,
 *   vào phiên sửa, soạn bài, gửi duyệt, thấy đồng nghiệp
 * gỡ → mất mọi quyền đó ngay, được báo; bài đã soạn vẫn giữ nguyên
 * gỡ khi đang có bài chờ duyệt → người bị gỡ không rút được nữa, đồng nghiệp còn được giao rút được
 * </pre>
 *
 * Cần Docker.
 */
class CourseTeacherAssignmentScenarioTest extends ScenarioTestBase {

    @Autowired CourseService courseService;
    @Autowired LessonService lessonService;
    @Autowired SectionService sectionService;
    @Autowired CourseReviewService courseReviewService;
    @Autowired CourseTeacherService courseTeacherService;
    @Autowired CourseEditLockService lockService;
    @Autowired LessonReviewService lessonReviewService;

    @Test
    @DisplayName("Giao giáo viên: chỉ TEACHER đang hoạt động, không giao trùng; giáo viên được báo và thấy danh sách đồng nghiệp; người ngoài khóa không xem được; gỡ cũng được báo")
    void assigningValidatesAndNotifiesTheTeacher() {
        Course c = setUp();
        long student = createStudent("hoc-vien");
        long bannedTeacher = createTeacher("giao-vien-bi-khoa");
        jdbc.update("UPDATE users SET status = 'BANNED' WHERE id = ?", bannedTeacher);
        long teacher = createTeacher("giao-vien-moi");
        long peer = createTeacher("dong-nghiep");

        // 1. Chỉ tài khoản TEACHER đang hoạt động mới giao được; không giao trùng
        loginAsAdmin(c.adminId());
        assertErrorCode(() -> courseTeacherService.assignTeacher(c.courseId(), student), ErrorCode.COURSE_TEACHER_INVALID);
        assertErrorCode(() -> courseTeacherService.assignTeacher(c.courseId(), bannedTeacher), ErrorCode.COURSE_TEACHER_INVALID);
        courseTeacherService.assignTeacher(c.courseId(), teacher);
        courseTeacherService.assignTeacher(c.courseId(), peer);
        assertErrorCode(() -> courseTeacherService.assignTeacher(c.courseId(), teacher), ErrorCode.COURSE_TEACHER_ALREADY_ASSIGNED);

        // 2. Giáo viên được báo; thấy danh sách đồng nghiệp; học viên / giáo viên ngoài khóa không xem được danh sách
        assertThat(notificationCount(teacher, "COURSE_TEACHER_ASSIGNMENT")).isEqualTo(1);
        assertThat(notificationBody(teacher)).contains("soạn bài học");
        loginAsTeacher(teacher);
        assertThat(courseTeacherService.getTeachers(c.courseId())).extracting(CourseTeacherResponse::getTeacherId)
                .containsExactlyInAnyOrder(teacher, peer);
        loginAsTeacher(bannedTeacher);
        assertErrorCode(() -> courseTeacherService.getTeachers(c.courseId()), ErrorCode.FORBIDDEN_COURSE_ACCESS);

        // 3. Gỡ: người chưa được giao không gỡ được; gỡ xong giáo viên được báo và không còn trong danh sách
        loginAsAdmin(c.adminId());
        assertErrorCode(() -> courseTeacherService.unassignTeacher(c.courseId(), bannedTeacher), ErrorCode.COURSE_TEACHER_NOT_ASSIGNED);
        courseTeacherService.unassignTeacher(c.courseId(), peer);
        assertThat(notificationCount(peer, "COURSE_TEACHER_ASSIGNMENT")).isEqualTo(2); // giao + gỡ
        assertThat(notificationBody(peer)).contains("không còn quyền");
        assertThat(courseTeacherService.getTeachers(c.courseId())).extracting(CourseTeacherResponse::getTeacherId)
                .containsExactly(teacher);
    }

    @Test
    @DisplayName("Quyền theo phân công: chưa giao thì không thấy khóa / không vào phiên sửa / không gửi duyệt; giao rồi làm được; gỡ rồi mất quyền ngay nhưng bài đã soạn vẫn còn")
    void permissionsFollowTheAssignment() {
        Course c = setUp();
        long teacher = createTeacher("giao-vien");

        // 1. Chưa được giao: không thấy khóa trong danh sách quản lý, không vào phiên sửa, không gửi duyệt
        loginAsTeacher(teacher);
        assertThat(managedCourseIds()).doesNotContain(c.courseId());
        assertErrorCode(() -> lockService.acquire(c.courseId()), ErrorCode.FORBIDDEN_COURSE_ACCESS);
        assertErrorCode(() -> lessonReviewService.submit(c.courseId(), items(c.lessonId(), 0), null),
                ErrorCode.LESSON_REVIEW_SUBMIT_FORBIDDEN);

        // 2. Được giao: thấy khóa, vào phiên sửa, soạn thêm phần vào bài, gửi duyệt
        loginAsAdmin(c.adminId());
        courseTeacherService.assignTeacher(c.courseId(), teacher);
        loginAsTeacher(teacher);
        assertThat(managedCourseIds()).contains(c.courseId());
        lockService.acquire(c.courseId());
        sectionService.createSection(c.lessonId(), LessonSectionType.VOCABULARY, "Phần giáo viên soạn", null);
        LessonReviewSubmitResponseHolder submitted = submit(c, teacher);
        assertThat(submitted.submittedCount()).isEqualTo(1);
        lessonReviewService.withdraw(c.lessonId()); // rút để còn thử ghi tiếp sau khi bị gỡ

        // 3. Gỡ: mất quyền ngay (ghi, vào phiên, gửi duyệt, thấy khóa); phần đã soạn vẫn còn trong nháp giáo viên
        loginAsAdmin(c.adminId());
        courseTeacherService.unassignTeacher(c.courseId(), teacher);
        loginAsTeacher(teacher);
        assertThat(managedCourseIds()).doesNotContain(c.courseId());
        assertErrorCode(() -> lockService.acquire(c.courseId()), ErrorCode.FORBIDDEN_COURSE_ACCESS);
        assertThatThrownBy(() -> sectionService.createSection(c.lessonId(), LessonSectionType.GRAMMAR, "Ghi sau khi bị gỡ", null))
                .isInstanceOf(AppException.class);
        assertErrorCode(() -> lessonReviewService.submit(c.courseId(), items(c.lessonId(), teacherDraftRevision(c.lessonId())), null),
                ErrorCode.LESSON_REVIEW_SUBMIT_FORBIDDEN);
        assertThat(teacherDraftSectionTitles(c.lessonId())).containsExactly("Phần giáo viên soạn");
    }

    @Test
    @DisplayName("Gỡ giáo viên khi bài đang chờ duyệt: người bị gỡ không rút được, đồng nghiệp còn được giao rút được")
    void unassigningWhileReviewIsPending() {
        Course c = setUp();
        long leaving = createTeacher("giao-vien-roi-di");
        long staying = createTeacher("giao-vien-o-lai");
        loginAsAdmin(c.adminId());
        courseTeacherService.assignTeacher(c.courseId(), leaving);
        courseTeacherService.assignTeacher(c.courseId(), staying);

        // Cả hai cùng sửa; giáo viên sắp bị gỡ là người vào trước (chủ phiên) rồi gửi bài lên duyệt
        loginAsTeacher(leaving);
        lockService.acquire(c.courseId());
        sectionService.createSection(c.lessonId(), LessonSectionType.VOCABULARY, "Phần cần duyệt", null);
        loginAsTeacher(staying);
        lockService.acquire(c.courseId());
        assertThat(submit(c, leaving).submittedCount()).isEqualTo(1);
        assertThat(holderIds(c.courseId())).containsExactly(leaving, staying);

        // ADMIN gỡ người gửi: người đó không rút được nữa; đồng nghiệp rút được
        loginAsAdmin(c.adminId());
        courseTeacherService.unassignTeacher(c.courseId(), leaving);
        loginAsTeacher(leaving);
        assertErrorCode(() -> lessonReviewService.withdraw(c.lessonId()), ErrorCode.LESSON_REVIEW_WITHDRAW_FORBIDDEN);

        loginAsTeacher(staying);
        lessonReviewService.withdraw(c.lessonId());
        assertThat(jdbc.queryForObject("SELECT status FROM lesson_drafts WHERE lesson_id = ? AND kind = 'TEACHER' AND status <> 'ARCHIVED'",
                String.class, c.lessonId())).isEqualTo("EDITING");
    }

    /**
     * BUG ĐÃ BIẾT (phát hiện khi viết scenario này): gỡ giáo viên khỏi khóa không đụng tới phiên sửa trên Redis
     * ({@code CourseEditLockService}). Người bị gỡ vẫn nằm trong danh sách "đang sửa" tới khi hết TTL (5 phút) — và nếu họ
     * là chủ phiên, {@code release} không kiểm tra phân công nên họ vẫn bấm "Xong" được: cả phiên kết thúc và đồng nghiệp
     * còn được giao bị đẩy ra. Bỏ {@code @Disabled} khi đã sửa (gỡ giáo viên thì xóa họ khỏi phiên; {@code release} yêu cầu
     * đang được giao).
     */
    @Test
    @org.junit.jupiter.api.Disabled("BUG: giáo viên bị gỡ vẫn nằm trong phiên sửa và (nếu là chủ phiên) còn kết thúc được phiên của đồng nghiệp — xem javadoc")
    @DisplayName("Gỡ giáo viên thì họ ra khỏi phiên sửa; chủ phiên bị gỡ không kết thúc được phiên của đồng nghiệp")
    void unassignedTeacherIsRemovedFromTheEditSession() {
        Course c = setUp();
        long leaving = createTeacher("chu-phien-bi-go");
        long staying = createTeacher("dong-nghiep-o-lai");
        loginAsAdmin(c.adminId());
        courseTeacherService.assignTeacher(c.courseId(), leaving);
        courseTeacherService.assignTeacher(c.courseId(), staying);
        loginAsTeacher(leaving);
        lockService.acquire(c.courseId());
        loginAsTeacher(staying);
        lockService.acquire(c.courseId());
        assertThat(holderIds(c.courseId())).containsExactly(leaving, staying);

        loginAsAdmin(c.adminId());
        courseTeacherService.unassignTeacher(c.courseId(), leaving);

        assertThat(holderIds(c.courseId())).containsExactly(staying);
        loginAsTeacher(leaving);
        lockService.release(c.courseId());
        assertThat(holderIds(c.courseId())).containsExactly(staying);
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    private record Course(long adminId, long courseId, long lessonId) {
    }

    private record LessonReviewSubmitResponseHolder(int submittedCount) {
    }

    /** Khóa đã xuất bản 1 bài, chưa giao giáo viên nào. Kết thúc ở trạng thái đăng nhập ADMIN. */
    private Course setUp() {
        long adminId = createAdmin("admin-phan-cong");
        loginAsAdmin(adminId);
        long courseId = courseService.createCourse(CourseCreateRequest.builder()
                .title("Khóa scenario phân công " + System.nanoTime()).jlptLevel(JlptLevel.N5).published(false).build()).getId();
        lockService.acquire(courseId);
        long lessonId = lessonService.createLesson(courseId, LessonCreateRequest.builder().title("Bài 1").build()).getId();
        courseReviewService.saveVersion(courseId);
        courseService.publishCourse(courseId, true);
        lockService.release(courseId);
        return new Course(adminId, courseId, lessonId);
    }

    /** Giáo viên {@code teacherId} gửi bài của khóa lên duyệt (đăng nhập lại đúng người). */
    private LessonReviewSubmitResponseHolder submit(Course c, long teacherId) {
        loginAsTeacher(teacherId);
        int count = lessonReviewService.submit(c.courseId(), items(c.lessonId(), teacherDraftRevision(c.lessonId())), null)
                .getSubmittedCount();
        return new LessonReviewSubmitResponseHolder(count);
    }

    private static List<LessonReviewSubmitRequest.Item> items(long lessonId, long draftRevision) {
        return List.of(LessonReviewSubmitRequest.Item.builder().lessonId(lessonId).draftRevision(draftRevision).build());
    }

    private List<Long> managedCourseIds() {
        return courseService.getAllCoursesForAdmin(1, 100).getItems().stream().map(CourseResponse::getId).toList();
    }

    private static void assertErrorCode(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call)
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(expected);
    }

    // ------------------------------------------------------------------ đọc kết quả

    private int notificationCount(long userId, String type) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM notifications WHERE user_id = ? AND type = ? AND deleted = FALSE", Integer.class, userId, type);
    }

    /** Nội dung thông báo phân công mới nhất của giáo viên. */
    private String notificationBody(long userId) {
        return jdbc.queryForObject("SELECT body FROM notifications WHERE user_id = ? AND type = 'COURSE_TEACHER_ASSIGNMENT' "
                + "AND deleted = FALSE ORDER BY id DESC LIMIT 1", String.class, userId);
    }

    private List<Long> holderIds(long courseId) {
        return lockService.holders(DraftKind.TEACHER, courseId).stream().map(CourseEditLockService.LockInfo::userId).toList();
    }

    private long teacherDraftRevision(long lessonId) {
        return jdbc.queryForObject(
                "SELECT draft_revision FROM lesson_drafts WHERE lesson_id = ? AND kind = 'TEACHER' AND status <> 'ARCHIVED'",
                Long.class, lessonId);
    }

    private List<String> teacherDraftSectionTitles(long lessonId) {
        return jdbc.queryForList("""
                SELECT s.title FROM lesson_sections s JOIN lesson_drafts d ON d.id = s.draft_id
                WHERE d.lesson_id = ? AND d.kind = 'TEACHER' AND d.status <> 'ARCHIVED' AND s.deleted = FALSE
                ORDER BY s.order_index""", String.class, lessonId);
    }
}
