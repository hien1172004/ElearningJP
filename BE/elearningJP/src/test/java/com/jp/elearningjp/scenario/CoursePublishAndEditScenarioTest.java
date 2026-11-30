package com.jp.elearningjp.scenario;

import com.jp.elearningjp.dto.request.curriculum.CourseCreateRequest;
import com.jp.elearningjp.dto.request.curriculum.LessonCreateRequest;
import com.jp.elearningjp.dto.request.curriculum.LessonUpdateRequest;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.service.curriculum.CourseEditLockService;
import com.jp.elearningjp.service.curriculum.CourseReviewService;
import com.jp.elearningjp.service.curriculum.CourseService;
import com.jp.elearningjp.service.curriculum.EnrollmentService;
import com.jp.elearningjp.service.curriculum.LessonService;
import com.jp.elearningjp.service.curriculum.ProgressService;
import com.jp.elearningjp.shared.enums.JlptLevel;
import com.jp.elearningjp.shared.enums.ProgressStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Scenario B1 + B5 — vòng đời nội dung khóa học: tạo → lưu phiên bản → xuất bản → sửa khi đã có học viên.
 *
 * <pre>
 * B1: ADMIN tạo khóa (nháp) → giữ khóa sửa → thêm bài → lưu phiên bản (snapshot) → xuất bản → học viên đăng ký, học
 * B5: ADMIN sửa nội dung đang xuất bản → học viên VẪN thấy bản đã xuất bản (snapshot) cùng tiến độ cũ
 *     → ADMIN lưu phiên bản mới → học viên thấy nội dung mới, tiến độ giữ nguyên, được thông báo
 * </pre>
 *
 * Điểm cần kiểm tra là chỗ nối giữa nội dung live (đang soạn), snapshot (bản học viên đọc), cờ xuất bản,
 * tiến độ học và thông báo. Cần Docker.
 */
class CoursePublishAndEditScenarioTest extends ScenarioTestBase {

    @Autowired CourseService courseService;
    @Autowired LessonService lessonService;
    @Autowired CourseReviewService courseReviewService;
    @Autowired CourseEditLockService courseEditLockService;
    @Autowired EnrollmentService enrollmentService;
    @Autowired ProgressService progressService;

    @Test
    @DisplayName("B1: khóa mới là nháp; chỉ sau khi ADMIN lưu phiên bản rồi xuất bản thì học viên mới đăng ký và học được")
    void adminCreatesSavesAndPublishesCourse() {
        long adminId = createAdmin("admin");
        long studentId = createStudent("hoc-vien");

        // 1. ADMIN tạo khóa: luôn là nháp, chưa có phiên bản nào
        loginAsAdmin(adminId);
        long courseId = courseService.createCourse(CourseCreateRequest.builder()
                .title("Khóa scenario B1").jlptLevel(JlptLevel.N5).published(true).build()).getId();
        assertThat(isPublished(courseId)).isFalse();
        assertThat(publishedVersionId(courseId)).isNull();

        // 2. Thêm bài (phải giữ khóa sửa khóa học) → bản đang soạn có thay đổi chưa lưu
        courseEditLockService.acquire(courseId);
        long lesson1 = lessonService.createLesson(courseId, lessonCreate("Bài 1")).getId();
        long lesson2 = lessonService.createLesson(courseId, lessonCreate("Bài 2")).getId();
        assertThat(hasUnpublishedChanges(courseId)).isTrue();

        // 3. Chưa lưu phiên bản thì không xuất bản được
        assertThatThrownBy(() -> courseService.publishCourse(courseId, true))
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(ErrorCode.COURSE_NOT_YET_APPROVED);

        // 4. Học viên chưa thấy khóa nháp
        loginAs(studentId);
        assertThatThrownBy(() -> enrollmentService.enrollInCourse(courseId)).isInstanceOf(AppException.class);

        // 5. ADMIN lưu phiên bản → có snapshot, hết "thay đổi chưa lưu"; rồi xuất bản
        loginAsAdmin(adminId);
        courseReviewService.saveVersion(courseId);
        assertThat(publishedVersionId(courseId)).isNotNull();
        assertThat(hasUnpublishedChanges(courseId)).isFalse();
        assertThat(isPublished(courseId)).isFalse(); // lưu phiên bản không tự xuất bản
        courseService.publishCourse(courseId, true);
        assertThat(isPublished(courseId)).isTrue();

        // 6. Học viên đăng ký và đọc bài theo bản đã xuất bản
        loginAs(studentId);
        enrollmentService.enrollInCourse(courseId);
        assertThat(lessonService.getLessonDetail(lesson1).getTitle()).isEqualTo("Bài 1");
        assertThat(lessonService.getLessonDetail(lesson2).getTitle()).isEqualTo("Bài 2");
        assertThat(progressService.startLesson(lesson1).getStatus()).isEqualTo(ProgressStatus.IN_PROGRESS);
    }

    @Test
    @DisplayName("B5: sửa bài đang có học viên — học viên vẫn thấy bản cũ tới khi ADMIN lưu phiên bản mới, tiến độ giữ nguyên, có thông báo")
    void editingPublishedCourseReachesStudentsOnlyAfterNewVersion() {
        long adminId = createAdmin("admin-sua");
        long studentId = createStudent("hoc-vien-dang-hoc");
        PublishedCourse course = adminPublishesCourseWithOneLesson(adminId, "Bài gốc");
        long versionV1 = publishedVersionId(course.courseId());

        // Học viên đã đăng ký, hoàn thành bài trước khi có thay đổi
        loginAs(studentId);
        enrollmentService.enrollInCourse(course.courseId());
        progressService.completeLesson(course.lessonId());
        assertThat(lessonService.getLessonDetail(course.lessonId()).getTitle()).isEqualTo("Bài gốc");
        assertThat(courseReviewNotificationCount(studentId)).isZero();

        // 1. ADMIN sửa bản đang soạn → live đổi, nhưng học viên chưa thấy
        loginAsAdmin(adminId);
        lessonService.updateLesson(course.lessonId(), lessonUpdate("Bài đã sửa"));
        assertThat(liveLessonTitle(course.lessonId())).isEqualTo("Bài đã sửa");
        assertThat(hasUnpublishedChanges(course.courseId())).isTrue();
        assertThat(publishedVersionId(course.courseId())).isEqualTo(versionV1);

        loginAs(studentId);
        assertThat(lessonService.getLessonDetail(course.lessonId()).getTitle()).isEqualTo("Bài gốc");
        assertThat(courseReviewNotificationCount(studentId)).isZero();

        // 2. ADMIN lưu phiên bản mới → học viên thấy nội dung mới, được thông báo
        loginAsAdmin(adminId);
        courseReviewService.saveVersion(course.courseId());
        assertThat(publishedVersionId(course.courseId())).isNotEqualTo(versionV1);
        assertThat(hasUnpublishedChanges(course.courseId())).isFalse();

        loginAs(studentId);
        assertThat(lessonService.getLessonDetail(course.lessonId()).getTitle()).isEqualTo("Bài đã sửa");
        assertThat(courseReviewNotificationCount(studentId)).isEqualTo(1);

        // 3. Tiến độ học viên không bị ảnh hưởng bởi phiên bản mới
        assertThat(progressService.getMyProgressForLesson(course.lessonId()).getStatus())
                .isEqualTo(ProgressStatus.COMPLETED);
        assertThat(enrollmentStatus(course.courseId(), studentId)).isEqualTo("COMPLETED");

        // 4. Không còn thay đổi thì lưu lại bị từ chối (không tạo phiên bản thừa)
        loginAsAdmin(adminId);
        assertThatThrownBy(() -> courseReviewService.saveVersion(course.courseId()))
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(ErrorCode.COURSE_SAVE_NO_CHANGES);
    }

    @Test
    @DisplayName("Không giữ khóa sửa khóa học thì ADMIN không thêm/sửa được bài")
    void editingRequiresHoldingTheEditLock() {
        long adminId = createAdmin("admin-khong-khoa");
        loginAsAdmin(adminId);
        long courseId = courseService.createCourse(CourseCreateRequest.builder()
                .title("Khóa scenario khóa sửa").jlptLevel(JlptLevel.N5).published(false).build()).getId();

        assertThatThrownBy(() -> lessonService.createLesson(courseId, lessonCreate("Bài 1")))
                .isInstanceOf(AppException.class);

        courseEditLockService.acquire(courseId);
        assertThat(lessonService.createLesson(courseId, lessonCreate("Bài 1")).getId()).isNotNull();
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    private record PublishedCourse(long courseId, long lessonId) {
    }

    /** ADMIN tạo khóa 1 bài → lưu phiên bản → xuất bản (đúng luồng B1), rồi trả quyền cho caller đăng nhập lại. */
    private PublishedCourse adminPublishesCourseWithOneLesson(long adminId, String lessonTitle) {
        loginAsAdmin(adminId);
        long courseId = courseService.createCourse(CourseCreateRequest.builder()
                .title("Khóa scenario " + System.nanoTime()).jlptLevel(JlptLevel.N5).published(true).build()).getId();
        courseEditLockService.acquire(courseId);
        long lessonId = lessonService.createLesson(courseId, lessonCreate(lessonTitle)).getId();
        courseReviewService.saveVersion(courseId);
        courseService.publishCourse(courseId, true);
        return new PublishedCourse(courseId, lessonId);
    }

    private static LessonCreateRequest lessonCreate(String title) {
        return LessonCreateRequest.builder().title(title).build();
    }

    private static LessonUpdateRequest lessonUpdate(String title) {
        return LessonUpdateRequest.builder().title(title).build();
    }

    // ------------------------------------------------------------------ đọc kết quả

    private boolean isPublished(long courseId) {
        return jdbc.queryForObject("SELECT is_published FROM courses WHERE id = ?", Boolean.class, courseId);
    }

    private boolean hasUnpublishedChanges(long courseId) {
        return jdbc.queryForObject("SELECT has_unpublished_changes FROM courses WHERE id = ?", Boolean.class, courseId);
    }

    private Long publishedVersionId(long courseId) {
        return jdbc.queryForObject("SELECT published_version_id FROM courses WHERE id = ?", Long.class, courseId);
    }

    private String liveLessonTitle(long lessonId) {
        return jdbc.queryForObject("SELECT title FROM lessons WHERE id = ?", String.class, lessonId);
    }

    private String enrollmentStatus(long courseId, long userId) {
        return jdbc.queryForObject(
                "SELECT status FROM course_enrollments WHERE course_id = ? AND user_id = ? AND deleted = FALSE",
                String.class, courseId, userId);
    }

    private int courseReviewNotificationCount(long userId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'COURSE_REVIEW'", Integer.class, userId);
    }
}
