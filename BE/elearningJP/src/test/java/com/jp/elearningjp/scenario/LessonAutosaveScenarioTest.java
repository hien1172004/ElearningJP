package com.jp.elearningjp.scenario;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jp.elearningjp.dto.request.curriculum.CourseCreateRequest;
import com.jp.elearningjp.dto.request.curriculum.LessonCreateRequest;
import com.jp.elearningjp.dto.request.curriculum.LessonReviewSubmitRequest;
import com.jp.elearningjp.dto.response.curriculum.LessonAutosaveResponse;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.service.curriculum.CourseEditLockService;
import com.jp.elearningjp.service.curriculum.CourseReviewService;
import com.jp.elearningjp.service.curriculum.CourseService;
import com.jp.elearningjp.service.curriculum.CourseTeacherService;
import com.jp.elearningjp.service.curriculum.EnrollmentService;
import com.jp.elearningjp.service.curriculum.LessonAutosaveService;
import com.jp.elearningjp.service.curriculum.LessonReviewService;
import com.jp.elearningjp.service.curriculum.LessonService;
import com.jp.elearningjp.service.curriculum.ProgressService;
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
 * Scenario B4 — tự lưu bản chưa lưu của form soạn bài (autosave).
 *
 * <pre>
 * ghi đè theo (người, bài, form), mã form / dung lượng / số bản bị giới hạn, mỗi người chỉ thấy bản của mình
 * chỉ ADMIN / giáo viên đang được giao; ghi được cả khi bài đang chờ duyệt, không đụng nội dung bài
 * job 3h30 dọn bản quá 30 ngày
 * bản live đổi (duyệt, lưu cả khóa) → người còn bản chưa lưu được báo "nháp đã cũ" nhưng bản tự lưu vẫn còn;
 *   duyệt "thay đổi lớn" → học viên đã hoàn thành bài được báo
 * </pre>
 *
 * Cần Docker.
 */
class LessonAutosaveScenarioTest extends ScenarioTestBase {

    @Autowired CourseService courseService;
    @Autowired LessonService lessonService;
    @Autowired SectionService sectionService;
    @Autowired CourseReviewService courseReviewService;
    @Autowired CourseTeacherService courseTeacherService;
    @Autowired CourseEditLockService lockService;
    @Autowired LessonReviewService lessonReviewService;
    @Autowired LessonAutosaveService autosaveService;
    @Autowired EnrollmentService enrollmentService;
    @Autowired ProgressService progressService;
    @Autowired ObjectMapper objectMapper;

    @Test
    @DisplayName("Ghi đè theo form; mã form, dung lượng và số bản bị giới hạn; mỗi người chỉ thấy bản của mình; xóa từng bản")
    void savingListingAndLimits() {
        Course c = setUp();
        loginAsTeacher(c.teacher1());

        // 1. Lưu 2 form, ghi đè 1 form: vẫn 2 bản, mới nhất đứng đầu, nội dung là bản ghi đè
        autosaveService.save(c.lessonId(), "section-form", json("v1"));
        autosaveService.save(c.lessonId(), "lesson-title", json("Tên bài"));
        autosaveService.save(c.lessonId(), "section-form", json("v2"));
        List<LessonAutosaveResponse> mine = autosaveService.list(c.lessonId());
        assertThat(mine).extracting(LessonAutosaveResponse::getFormKey).containsExactly("section-form", "lesson-title");
        assertThat(mine.get(0).getContent().path("text").asText()).isEqualTo("v2");

        // 2. Mã form sai bị từ chối: chữ hoa, bắt đầu bằng số, rỗng, quá dài, ký tự lạ
        for (String bad : new String[]{"Section", "1form", "", "a".repeat(101), "form key", "form/1"}) {
            assertErrorCode(() -> autosaveService.save(c.lessonId(), bad, json("x")), ErrorCode.LESSON_AUTOSAVE_KEY_INVALID);
        }

        // 3. Quá 64 KB bị từ chối; đạt 50 bản thì không thêm form mới được nhưng vẫn ghi đè được form cũ
        assertErrorCode(() -> autosaveService.save(c.lessonId(), "big", json("x".repeat(70_000))), ErrorCode.LESSON_AUTOSAVE_TOO_LARGE);
        for (int i = 0; i < 48; i++) {
            autosaveService.save(c.lessonId(), "f" + i, json("n" + i));
        }
        assertThat(autosaveService.list(c.lessonId())).hasSize(50);
        assertErrorCode(() -> autosaveService.save(c.lessonId(), "f-extra", json("x")), ErrorCode.LESSON_AUTOSAVE_TOO_MANY);
        autosaveService.save(c.lessonId(), "f0", json("ghi đè khi đã đủ 50"));
        assertThat(autosaveService.list(c.lessonId())).hasSize(50);

        // 4. Người khác (kể cả giáo viên cùng khóa và ADMIN) không thấy bản của mình
        loginAsTeacher(c.teacher2());
        assertThat(autosaveService.list(c.lessonId())).isEmpty();
        loginAsAdmin(c.adminId());
        assertThat(autosaveService.list(c.lessonId())).isEmpty();

        // 5. Xóa 1 bản: chỉ bản đó mất; xóa bản không có thì bỏ qua; mã sai bị từ chối
        loginAsTeacher(c.teacher1());
        autosaveService.delete(c.lessonId(), "lesson-title");
        autosaveService.delete(c.lessonId(), "khong-ton-tai");
        assertThat(autosaveService.list(c.lessonId())).extracting(LessonAutosaveResponse::getFormKey)
                .contains("section-form").doesNotContain("lesson-title");
        assertErrorCode(() -> autosaveService.delete(c.lessonId(), "BAD"), ErrorCode.LESSON_AUTOSAVE_KEY_INVALID);
    }

    @Test
    @DisplayName("Chỉ ADMIN / giáo viên đang được giao dùng được; ghi được khi bài đang chờ duyệt và không cần phiên sửa; không đụng nội dung bài; bị gỡ thì mất quyền")
    void accessAndIndependenceFromTheLessonContent() {
        Course c = setUp();
        long stranger = createTeacher("giao-vien-la");
        long student = createStudent("hoc-vien");

        // 1. Học viên và giáo viên không được giao không đọc / ghi được
        loginAs(student);
        assertErrorCode(() -> autosaveService.save(c.lessonId(), "form", json("x")), ErrorCode.FORBIDDEN_LESSON_ACCESS);
        loginAsTeacher(stranger);
        assertErrorCode(() -> autosaveService.list(c.lessonId()), ErrorCode.FORBIDDEN_LESSON_ACCESS);

        // 2. Giáo viên được giao: ghi không cần vào phiên sửa; gửi duyệt xong (nháp bị khóa) vẫn ghi được; nội dung bài không đổi
        loginAsTeacher(c.teacher1());
        lockService.acquire(c.courseId());
        sectionService.createSection(c.lessonId(), LessonSectionType.VOCABULARY, "Phần cần duyệt", null);
        lockService.release(c.courseId());
        long revisionBefore = teacherDraftRevision(c.lessonId());
        assertThat(lessonReviewService.submit(c.courseId(), items(c.lessonId(), revisionBefore), null).getSubmittedCount()).isEqualTo(1);
        autosaveService.save(c.lessonId(), "ghi-khi-cho-duyet", json("đang gõ dở"));
        assertThat(autosaveService.list(c.lessonId())).hasSize(1);
        assertThat(teacherDraftRevision(c.lessonId())).isEqualTo(revisionBefore);
        assertThat(teacherDraftStatus(c.lessonId())).isEqualTo("SUBMITTED");

        // 3. ADMIN cũng dùng được (bản riêng của họ); giáo viên bị gỡ thì không đọc / ghi được nữa
        loginAsAdmin(c.adminId());
        autosaveService.save(c.lessonId(), "admin-form", json("của admin"));
        assertThat(autosaveService.list(c.lessonId())).extracting(LessonAutosaveResponse::getFormKey).containsExactly("admin-form");
        courseTeacherService.unassignTeacher(c.courseId(), c.teacher1());
        loginAsTeacher(c.teacher1());
        assertErrorCode(() -> autosaveService.list(c.lessonId()), ErrorCode.FORBIDDEN_LESSON_ACCESS);
        assertErrorCode(() -> autosaveService.save(c.lessonId(), "form", json("x")), ErrorCode.FORBIDDEN_LESSON_ACCESS);
    }

    @Test
    @DisplayName("Job dọn: bản không đụng tới quá 30 ngày bị xóa, bản mới giữ lại")
    void cleanupRemovesOnlyStaleAutosaves() {
        Course c = setUp();
        loginAsTeacher(c.teacher1());
        autosaveService.save(c.lessonId(), "cu", json("cũ"));
        autosaveService.save(c.lessonId(), "moi", json("mới"));
        jdbc.update("UPDATE lesson_autosaves SET updated_at = now() - interval '31 days' WHERE user_id = ? AND form_key = 'cu'", c.teacher1());

        autosaveService.cleanup();

        assertThat(autosaveService.list(c.lessonId())).extracting(LessonAutosaveResponse::getFormKey).containsExactly("moi");
    }

    @Test
    @DisplayName("Bản live đổi: người còn bản chưa lưu được báo 'nháp đã cũ' (bản tự lưu vẫn còn), người không có thì không; duyệt thay đổi lớn báo học viên đã hoàn thành; lưu cả khóa báo mọi bài của khóa")
    void liveChangesWarnPeopleWithStaleAutosaves() {
        Course c = setUp();
        long bystander = createTeacher("giao-vien-khong-tu-luu");
        loginAsAdmin(c.adminId());
        courseTeacherService.assignTeacher(c.courseId(), bystander);
        long student = createStudent("hoc-vien-da-xong");
        loginAs(student);
        enrollmentService.enrollInCourse(c.courseId());
        progressService.completeLesson(c.lessonId());

        // Giáo viên 1 soạn + gửi duyệt; cả giáo viên 1 và 2 đều đang có bản chưa lưu của bài
        loginAsTeacher(c.teacher1());
        lockService.acquire(c.courseId());
        sectionService.createSection(c.lessonId(), LessonSectionType.VOCABULARY, "Nội dung mới", null);
        autosaveService.save(c.lessonId(), "form-1", json("gv1 gõ dở"));
        loginAsTeacher(c.teacher2());
        autosaveService.save(c.lessonId(), "form-2", json("gv2 gõ dở"));
        loginAsTeacher(c.teacher1());
        long requestId = lessonReviewService.submit(c.courseId(), items(c.lessonId(), teacherDraftRevision(c.lessonId())), null)
                .getResults().get(0).getRequestId();

        // 1. ADMIN duyệt "thay đổi lớn": 2 người có bản chưa lưu được báo, người không có thì không; học viên đã xong bài được báo
        loginAsAdmin(c.adminId());
        lessonReviewService.approve(requestId, null, true);
        assertThat(notificationCount(c.teacher1(), "DRAFT_STALE")).isEqualTo(1);
        assertThat(notificationCount(c.teacher2(), "DRAFT_STALE")).isEqualTo(1);
        assertThat(notificationCount(bystander, "DRAFT_STALE")).isZero();
        assertThat(notificationCount(student, "LESSON_UPDATED")).isEqualTo(1);

        // 2. Bản tự lưu vẫn còn để chép lại phần chưa lưu
        loginAsTeacher(c.teacher2());
        assertThat(autosaveService.list(c.lessonId())).extracting(LessonAutosaveResponse::getFormKey).containsExactly("form-2");

        // 3. ADMIN sửa và "Lưu cả khóa": người còn bản chưa lưu của bất kỳ bài nào trong khóa được báo thêm một lần
        loginAsAdmin(c.adminId());
        lockService.acquire(c.courseId());
        lessonService.createLesson(c.courseId(), LessonCreateRequest.builder().title("Bài thêm").build());
        courseReviewService.saveVersion(c.courseId());
        assertThat(notificationCount(c.teacher2(), "DRAFT_STALE")).isEqualTo(2);
        assertThat(notificationCount(bystander, "DRAFT_STALE")).isZero();
        assertThat(notificationCount(student, "LESSON_UPDATED")).isEqualTo(1); // "lưu cả khóa" không phải thay đổi lớn theo bài
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    private record Course(long adminId, long teacher1, long teacher2, long courseId, long lessonId) {
    }

    /** Khóa đã xuất bản 1 bài, giao 2 giáo viên. Kết thúc ở trạng thái đăng nhập ADMIN. */
    private Course setUp() {
        long adminId = createAdmin("admin-tu-luu");
        long teacher1 = createTeacher("giao-vien-1");
        long teacher2 = createTeacher("giao-vien-2");
        loginAsAdmin(adminId);
        long courseId = courseService.createCourse(CourseCreateRequest.builder()
                .title("Khóa scenario tự lưu " + System.nanoTime()).jlptLevel(JlptLevel.N5).published(false).build()).getId();
        lockService.acquire(courseId);
        long lessonId = lessonService.createLesson(courseId, LessonCreateRequest.builder().title("Bài 1").build()).getId();
        courseReviewService.saveVersion(courseId);
        courseService.publishCourse(courseId, true);
        courseTeacherService.assignTeacher(courseId, teacher1);
        courseTeacherService.assignTeacher(courseId, teacher2);
        lockService.release(courseId);
        return new Course(adminId, teacher1, teacher2, courseId, lessonId);
    }

    private JsonNode json(String text) {
        return objectMapper.createObjectNode().put("text", text);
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

    private int notificationCount(long userId, String type) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM notifications WHERE user_id = ? AND type = ? AND deleted = FALSE", Integer.class, userId, type);
    }
}
