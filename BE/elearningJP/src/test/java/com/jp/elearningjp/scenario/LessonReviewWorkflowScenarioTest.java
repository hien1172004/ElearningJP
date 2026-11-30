package com.jp.elearningjp.scenario;

import com.jp.elearningjp.dto.request.curriculum.CourseCreateRequest;
import com.jp.elearningjp.dto.request.curriculum.LessonCreateRequest;
import com.jp.elearningjp.dto.request.curriculum.LessonReviewSubmitRequest;
import com.jp.elearningjp.dto.response.curriculum.LessonReviewSubmitResponse;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.service.curriculum.CourseEditLockService;
import com.jp.elearningjp.service.curriculum.CourseReviewService;
import com.jp.elearningjp.service.curriculum.CourseService;
import com.jp.elearningjp.service.curriculum.CourseTeacherService;
import com.jp.elearningjp.service.curriculum.EnrollmentService;
import com.jp.elearningjp.service.curriculum.LessonReviewService;
import com.jp.elearningjp.service.curriculum.LessonService;
import com.jp.elearningjp.service.curriculum.SectionService;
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
 * Scenario B2 — giáo viên soạn bài, gửi duyệt; ADMIN duyệt / từ chối; giáo viên rút yêu cầu.
 *
 * <pre>
 * giáo viên (được giao, giữ khóa sửa) thêm nội dung vào nháp → gửi duyệt (nháp bị khóa, ADMIN được báo)
 *   → ADMIN duyệt  : bản chụp lúc gửi lên bản học viên đang học, giáo viên được báo
 *   → ADMIN từ chối: nháp mở lại, bản học viên không đổi, giáo viên được báo kèm lý do
 *   → giáo viên rút : yêu cầu đóng, ADMIN được báo, không còn duyệt được
 * </pre>
 *
 * Học viên chỉ thấy nội dung giáo viên soạn SAU KHI được duyệt. Cần Docker.
 */
class LessonReviewWorkflowScenarioTest extends ScenarioTestBase {

    @Autowired CourseService courseService;
    @Autowired LessonService lessonService;
    @Autowired SectionService sectionService;
    @Autowired CourseReviewService courseReviewService;
    @Autowired CourseTeacherService courseTeacherService;
    @Autowired CourseEditLockService courseEditLockService;
    @Autowired LessonReviewService lessonReviewService;
    @Autowired EnrollmentService enrollmentService;

    @Test
    @DisplayName("Duyệt: giáo viên gửi → nháp khóa, ADMIN được báo, học viên chưa thấy → ADMIN duyệt → học viên thấy nội dung, giáo viên được báo")
    void teacherSubmitsAndAdminApproves() {
        Setup s = setUp();

        // 1. Giáo viên soạn thêm 1 phần vào bài rồi gửi duyệt
        teacherAddsSection(s, "Từ vựng mới");
        LessonReviewSubmitResponse submitted = teacherSubmits(s, "Nhờ admin duyệt giúp");
        assertThat(submitted.getSubmittedCount()).isEqualTo(1);
        long requestId = submitted.getResults().get(0).getRequestId();
        assertThat(requestStatus(requestId)).isEqualTo("PENDING");
        assertThat(teacherDraftStatus(s.lessonId())).isEqualTo("SUBMITTED");
        assertThat(notificationCount(s.adminId(), "LESSON_SUBMITTED")).isEqualTo(1);

        // 2. Đang chờ duyệt: gửi lại bị từ chối, học viên chưa thấy gì
        LessonReviewSubmitResponse again = teacherSubmits(s, null);
        assertThat(again.getSubmittedCount()).isZero();
        assertThat(again.getResults().get(0).getCode()).isEqualTo(ErrorCode.LESSON_REVIEW_ALREADY_PENDING.getCode());
        loginAs(s.studentId());
        assertThat(sectionService.getLessonSections(s.lessonId())).isEmpty();

        // 3. ADMIN duyệt → bản chụp lúc gửi thành bản học viên đang học
        long versionBefore = publishedVersionId(s.courseId());
        loginAsAdmin(s.adminId());
        lessonReviewService.approve(requestId, "Ổn", false);

        assertThat(requestStatus(requestId)).isEqualTo("APPROVED");
        assertThat(teacherDraftStatus(s.lessonId())).isEqualTo("EDITING");
        assertThat(publishedVersionId(s.courseId())).isNotEqualTo(versionBefore);
        loginAs(s.studentId());
        assertThat(sectionService.getLessonSections(s.lessonId()))
                .extracting(section -> section.getTitle()).containsExactly("Từ vựng mới");
        assertThat(notificationCount(s.teacherId(), "LESSON_APPROVED")).isEqualTo(1);

        // 4. Yêu cầu đã duyệt không duyệt / từ chối lại được
        loginAsAdmin(s.adminId());
        assertErrorCode(() -> lessonReviewService.reject(requestId, "Muộn rồi"), ErrorCode.LESSON_REVIEW_NOT_PENDING);
    }

    @Test
    @DisplayName("Từ chối rồi rút: nháp mở lại, học viên không thấy gì, giáo viên nhận lý do; gửi lại rồi rút thì yêu cầu đóng và ADMIN được báo")
    void adminRejectsThenTeacherResubmitsAndWithdraws() {
        Setup s = setUp();
        teacherAddsSection(s, "Ngữ pháp mới");
        long firstRequest = teacherSubmits(s, null).getResults().get(0).getRequestId();

        // 1. ADMIN từ chối kèm lý do → nháp mở lại, bản học viên giữ nguyên, giáo viên nhận lý do
        loginAsAdmin(s.adminId());
        lessonReviewService.reject(firstRequest, "Thiếu ví dụ");
        assertThat(requestStatus(firstRequest)).isEqualTo("REJECTED");
        assertThat(teacherDraftStatus(s.lessonId())).isEqualTo("EDITING");
        loginAs(s.studentId());
        assertThat(sectionService.getLessonSections(s.lessonId())).isEmpty();
        assertThat(notificationCount(s.teacherId(), "LESSON_REJECTED")).isEqualTo(1);
        assertThat(notificationBody(s.teacherId(), "LESSON_REJECTED")).contains("Thiếu ví dụ");

        // 2. Giáo viên gửi lại (nháp còn nguyên nội dung) rồi rút
        long secondRequest = teacherSubmits(s, null).getResults().get(0).getRequestId();
        assertThat(secondRequest).isNotEqualTo(firstRequest);
        loginAsTeacher(s.teacherId());
        lessonReviewService.withdraw(s.lessonId());
        assertThat(requestStatus(secondRequest)).isEqualTo("WITHDRAWN");
        assertThat(teacherDraftStatus(s.lessonId())).isEqualTo("EDITING");
        assertThat(notificationCount(s.adminId(), "LESSON_WITHDRAWN")).isEqualTo(1);

        // 3. Yêu cầu đã rút thì ADMIN không duyệt được
        loginAsAdmin(s.adminId());
        assertErrorCode(() -> lessonReviewService.approve(secondRequest, null, false), ErrorCode.LESSON_REVIEW_NOT_PENDING);
        loginAs(s.studentId());
        assertThat(sectionService.getLessonSections(s.lessonId())).isEmpty();
    }

    @Test
    @DisplayName("Chặn gửi duyệt sai: ADMIN, giáo viên không được giao, danh sách rỗng, bài không có thay đổi, bản nháp đã cũ")
    void submitIsGuarded() {
        Setup s = setUp();
        long strangerTeacher = createTeacher("giao-vien-la");

        // ADMIN không gửi duyệt (họ lưu thẳng); giáo viên không được giao cũng không
        loginAsAdmin(s.adminId());
        assertErrorCode(() -> lessonReviewService.submit(s.courseId(), items(s.lessonId(), 0), null),
                ErrorCode.LESSON_REVIEW_SUBMIT_FORBIDDEN);
        loginAsTeacher(strangerTeacher);
        assertErrorCode(() -> lessonReviewService.submit(s.courseId(), items(s.lessonId(), 0), null),
                ErrorCode.LESSON_REVIEW_SUBMIT_FORBIDDEN);

        // Giáo viên được giao: danh sách rỗng; bài chưa sửa gì → không có thay đổi
        loginAsTeacher(s.teacherId());
        assertErrorCode(() -> lessonReviewService.submit(s.courseId(), List.of(), null), ErrorCode.LESSON_REVIEW_EMPTY);
        LessonReviewSubmitResponse noChange = teacherSubmits(s, null);
        assertThat(noChange.getSubmittedCount()).isZero();
        assertThat(noChange.getResults().get(0).getCode()).isEqualTo(ErrorCode.LESSON_REVIEW_NO_CHANGES.getCode());

        // Sửa xong nhưng gửi kèm phiên bản nháp cũ (có người vừa sửa) → xung đột, không tự gửi
        teacherAddsSection(s, "Phần mới");
        LessonReviewSubmitResponse stale = lessonReviewService.submit(s.courseId(),
                items(s.lessonId(), teacherDraftRevision(s.lessonId()) + 5), null);
        assertThat(stale.getSubmittedCount()).isZero();
        assertThat(stale.getResults().get(0).getCode()).isEqualTo(ErrorCode.CONCURRENT_MODIFICATION.getCode());
        assertThat(teacherDraftStatus(s.lessonId())).isEqualTo("EDITING");
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    private record Setup(long adminId, long teacherId, long studentId, long courseId, long lessonId) {
    }

    /**
     * Khóa đã xuất bản 1 bài (chưa có phần nào) với 1 giáo viên được giao và 1 học viên đã đăng ký.
     * Kết thúc ở trạng thái đăng nhập ADMIN.
     */
    private Setup setUp() {
        long adminId = createAdmin("admin-duyet");
        long teacherId = createTeacher("giao-vien");
        long studentId = createStudent("hoc-vien");

        loginAsAdmin(adminId);
        long courseId = courseService.createCourse(CourseCreateRequest.builder()
                .title("Khóa scenario duyệt " + System.nanoTime()).jlptLevel(JlptLevel.N5).published(false).build()).getId();
        courseEditLockService.acquire(courseId);
        long lessonId = lessonService.createLesson(courseId, LessonCreateRequest.builder().title("Bài 1").build()).getId();
        courseReviewService.saveVersion(courseId);
        courseService.publishCourse(courseId, true);
        courseTeacherService.assignTeacher(courseId, teacherId);

        loginAs(studentId);
        enrollmentService.enrollInCourse(courseId);

        loginAsAdmin(adminId);
        return new Setup(adminId, teacherId, studentId, courseId, lessonId);
    }

    /** Giáo viên giữ khóa sửa khóa học phía mình rồi thêm 1 phần vào bài (làm nháp giáo viên có thay đổi). */
    private void teacherAddsSection(Setup s, String title) {
        loginAsTeacher(s.teacherId());
        courseEditLockService.acquire(s.courseId());
        sectionService.createSection(s.lessonId(), LessonSectionType.VOCABULARY, title, null);
    }

    private LessonReviewSubmitResponse teacherSubmits(Setup s, String note) {
        loginAsTeacher(s.teacherId());
        return lessonReviewService.submit(s.courseId(), items(s.lessonId(), teacherDraftRevision(s.lessonId())), note);
    }

    private static List<LessonReviewSubmitRequest.Item> items(long lessonId, long draftRevision) {
        return List.of(LessonReviewSubmitRequest.Item.builder().lessonId(lessonId).draftRevision(draftRevision).build());
    }

    private static void assertErrorCode(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call)
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(expected);
    }

    // ------------------------------------------------------------------ đọc kết quả

    private long teacherDraftRevision(long lessonId) {
        return jdbc.queryForObject(
                "SELECT draft_revision FROM lesson_drafts WHERE lesson_id = ? AND kind = 'TEACHER' AND status <> 'ARCHIVED'",
                Long.class, lessonId);
    }

    private String teacherDraftStatus(long lessonId) {
        return jdbc.queryForObject(
                "SELECT status FROM lesson_drafts WHERE lesson_id = ? AND kind = 'TEACHER' AND status <> 'ARCHIVED'",
                String.class, lessonId);
    }

    private String requestStatus(long requestId) {
        return jdbc.queryForObject("SELECT status FROM lesson_review_requests WHERE id = ?", String.class, requestId);
    }

    private long publishedVersionId(long courseId) {
        return jdbc.queryForObject("SELECT published_version_id FROM courses WHERE id = ?", Long.class, courseId);
    }

    private int notificationCount(long userId, String type) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM notifications WHERE user_id = ? AND type = ?", Integer.class, userId, type);
    }

    private String notificationBody(long userId, String type) {
        return jdbc.queryForObject(
                "SELECT body FROM notifications WHERE user_id = ? AND type = ? ORDER BY id DESC LIMIT 1",
                String.class, userId, type);
    }
}
