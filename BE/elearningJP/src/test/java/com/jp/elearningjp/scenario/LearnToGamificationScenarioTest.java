package com.jp.elearningjp.scenario;

import com.jp.elearningjp.dto.request.curriculum.LessonProgressUpdateRequest;
import com.jp.elearningjp.dto.response.curriculum.EnrollmentResponse;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.repository.gamification.StudyEventRepository;
import com.jp.elearningjp.service.curriculum.EnrollmentService;
import com.jp.elearningjp.service.curriculum.ProgressService;
import com.jp.elearningjp.service.gamification.StudyTrackerService;
import com.jp.elearningjp.service.gamification.XpService;
import com.jp.elearningjp.service.progress.LeaderboardService;
import com.jp.elearningjp.service.progress.LeaderboardWeekUtil;
import com.jp.elearningjp.shared.enums.EnrollmentStatus;
import com.jp.elearningjp.shared.enums.LessonSectionType;
import com.jp.elearningjp.shared.enums.LookupTargetType;
import com.jp.elearningjp.shared.enums.ProgressStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Scenario A2 + A3 — học viên học hết một khóa và tiến độ học (từ đã học, bảng xếp hạng) đi theo.
 *
 * <pre>
 * đăng ký khóa → bắt đầu bài → xem section → hoàn thành bài 1 → hoàn thành bài 2 (bài cuối) → khóa COMPLETED
 * tra từ → mục mới được đếm đúng một lần → điểm bảng xếp hạng = từ mới + bài đã hoàn thành
 * </pre>
 *
 * Hệ thống tính tiến độ theo <b>từ đã học</b> ({@code user_learned_items}, {@code new_items_learned}), không theo XP
 * nên scenario không kiểm tra XP. Từng test thường chỉ phủ một đoạn; scenario kiểm tra chỗ nối giữa các đoạn
 * (bài học ↔ thống kê ngày ↔ từ đã học ↔ Redis). Cần Docker.
 */
class LearnToGamificationScenarioTest extends ScenarioTestBase {

    @Autowired EnrollmentService enrollmentService;
    @Autowired ProgressService progressService;
    @Autowired StudyTrackerService studyTrackerService;
    @Autowired XpService xpService; // chỉ để đọc cấu hình điểm bảng xếp hạng (learned_item_points / lesson_points)
    @Autowired LeaderboardService leaderboardService;
    @Autowired Clock clock;
    @Autowired StudyEventRepository studyEventRepository;

    @Test
    @DisplayName("Học trọn khóa 2 bài: tiến độ, trạng thái khóa và thống kê ngày đi đúng theo từng bước")
    void studentFinishesWholeCourse() {
        long studentId = createStudent("hoc-vien");
        CourseFixture course = createPublishedCourse(2);
        long lesson1 = course.lessonIds().get(0);
        long lesson2 = course.lessonIds().get(1);
        loginAs(studentId);

        // 1. Đăng ký khóa
        EnrollmentResponse enrollment = enrollmentService.enrollInCourse(course.courseId());
        assertThat(enrollment.getStatus()).isEqualTo(EnrollmentStatus.ACTIVE);
        assertThat(enrollment.getProgressPercent()).isZero();

        // 2. Bắt đầu bài 1, xem một phần nội dung — chưa tính hoàn thành
        assertThat(progressService.startLesson(lesson1).getStatus()).isEqualTo(ProgressStatus.IN_PROGRESS);
        progressService.updateSectionProgress(lesson1, sectionProgress(LessonSectionType.VOCABULARY, 3));
        assertThat(dailyStat("lessons_completed", studentId)).isZero();

        // 3. Hoàn thành bài 1 → khóa còn ACTIVE ở 50%, thống kê ngày ghi nhận 1 bài
        assertThat(progressService.completeLesson(lesson1).getStatus()).isEqualTo(ProgressStatus.COMPLETED);
        assertThat(enrollmentStatus(course.courseId(), studentId)).isEqualTo(EnrollmentStatus.ACTIVE);
        assertThat(courseProgressPercent(course.courseId())).isEqualTo(50);
        assertThat(dailyStat("lessons_completed", studentId)).isEqualTo(1);
        assertThat(studyEventCount(studentId)).isEqualTo(1);

        // 4. Hoàn thành bài cuối → khóa COMPLETED, thống kê ngày cộng dồn
        progressService.startLesson(lesson2);
        progressService.completeLesson(lesson2);
        assertThat(enrollmentStatus(course.courseId(), studentId)).isEqualTo(EnrollmentStatus.COMPLETED);
        assertThat(courseProgressPercent(course.courseId())).isEqualTo(100);
        assertThat(dailyStat("lessons_completed", studentId)).isEqualTo(2);
        assertThat(studyEventCount(studentId)).isEqualTo(2);
    }

    @Test
    @DisplayName("Tra từ: mỗi từ chỉ được đếm 'đã học' một lần dù tra lại; số lần tra vẫn cộng dồn; điểm xếp hạng theo từ mới")
    void lookingUpWordsCountsEachNewWordOnce() {
        long studentId = createStudent("hoc-tu");
        String weekKey = LeaderboardWeekUtil.currentWeekKey(clock);
        long wordA = 900_001L;
        long wordB = 900_002L;

        studyTrackerService.recordLookup(studentId, LookupTargetType.VOCAB, wordA, null); // từ mới
        studyTrackerService.recordLookup(studentId, LookupTargetType.VOCAB, wordB, null); // từ mới
        studyTrackerService.recordLookup(studentId, LookupTargetType.VOCAB, wordA, null); // tra lại từ cũ

        assertThat(learnedItemCount(studentId)).isEqualTo(2);
        assertThat(dailyStat("new_items_learned", studentId)).isEqualTo(2);
        assertThat(dailyStat("lookups", studentId)).isEqualTo(3);
        assertThat(leaderboardService.getScore(studentId, weekKey))
                .isEqualTo(2L * xpService.getLearnedItemPoints());
    }

    @Test
    @DisplayName("Hoàn thành bài rồi học từ mới: điểm bảng xếp hạng = từ mới × điểm từ + bài đã xong × điểm bài; tra chữ Hán không được tính")
    void leaderboardScoreCombinesLearnedWordsAndCompletedLessons() {
        long studentId = createStudent("hoc-ca-hai");
        CourseFixture course = createPublishedCourse(1);
        String weekKey = LeaderboardWeekUtil.currentWeekKey(clock);
        loginAs(studentId);

        enrollmentService.enrollInCourse(course.courseId());
        progressService.completeLesson(course.lessonIds().get(0));
        studyTrackerService.recordLookup(studentId, LookupTargetType.VOCAB, 900_101L, null);
        studyTrackerService.recordLookup(studentId, LookupTargetType.KANJI, null, "日"); // chữ Hán: không tính

        assertThat(learnedItemCount(studentId)).isEqualTo(1);
        assertThat(dailyStat("lessons_completed", studentId)).isEqualTo(1);
        assertThat(dailyStat("new_items_learned", studentId)).isEqualTo(1);
        assertThat(dailyStat("lookups", studentId)).isEqualTo(1);
        assertThat(leaderboardService.getScore(studentId, weekKey))
                .isEqualTo(1L * xpService.getLearnedItemPoints() + xpService.getLessonPoints());
    }

    @Test
    @DisplayName("Top từ tra nhiều nhất chỉ xếp hạng từ vựng, bỏ qua chữ Hán và ngữ pháp")
    void topLookupsOnlyRankVocabulary() {
        long studentId = createStudent("top-tra");
        long word = 900_201L;

        studyTrackerService.recordLookup(studentId, LookupTargetType.VOCAB, word, null);
        studyTrackerService.recordLookup(studentId, LookupTargetType.KANJI, null, "日");
        studyTrackerService.recordLookup(studentId, LookupTargetType.KANJI, null, "日");
        studyTrackerService.recordLookup(studentId, LookupTargetType.GRAMMAR, 900_301L, null);

        List<Object[]> allTime = studyEventRepository.countTopLookupsAllTime(studentId, 10);
        List<Object[]> inRange = studyEventRepository.countTopLookupsInRange(
                studentId, Instant.now().minus(1, ChronoUnit.DAYS), Instant.now().plus(1, ChronoUnit.DAYS), 10);

        for (List<Object[]> rows : List.of(allTime, inRange)) {
            assertThat(rows).hasSize(1);
            assertThat(rows.get(0)[0].toString()).isEqualTo("VOCAB");
            assertThat(((Number) rows.get(0)[1]).longValue()).isEqualTo(word);
        }
    }

    @Test
    @DisplayName("Hoàn thành lại bài đã xong bị từ chối và không ghi nhận thêm lần hai")
    void completingSameLessonTwiceIsRejectedAndNotRecordedTwice() {
        long studentId = createStudent("hoc-vien-trung");
        CourseFixture course = createPublishedCourse(2);
        long lesson1 = course.lessonIds().get(0);
        loginAs(studentId);

        enrollmentService.enrollInCourse(course.courseId());
        progressService.completeLesson(lesson1);

        assertThatThrownBy(() -> progressService.completeLesson(lesson1))
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(ErrorCode.PROGRESS_ALREADY_COMPLETED);

        assertThat(dailyStat("lessons_completed", studentId)).isEqualTo(1);
        assertThat(studyEventCount(studentId)).isEqualTo(1);
        assertThat(courseProgressPercent(course.courseId())).isEqualTo(50);
    }

    @Test
    @DisplayName("Chưa đăng ký khóa thì không hoàn thành được bài và không có thống kê nào được ghi")
    void notEnrolledStudentGetsNothing() {
        long studentId = createStudent("chua-dang-ky");
        CourseFixture course = createPublishedCourse(1);
        long lesson1 = course.lessonIds().get(0);
        loginAs(studentId);

        assertThatThrownBy(() -> progressService.completeLesson(lesson1))
                .isInstanceOf(AppException.class);

        assertThat(dailyStat("lessons_completed", studentId)).isZero();
        assertThat(studyEventCount(studentId)).isZero();
    }

    // ------------------------------------------------------------------ dựng dữ liệu / đọc kết quả

    private static LessonProgressUpdateRequest sectionProgress(LessonSectionType type, int viewed) {
        LessonProgressUpdateRequest request = new LessonProgressUpdateRequest();
        request.setSectionType(type);
        request.setViewedCount(viewed);
        return request;
    }

    private int studyEventCount(long userId) {
        return jdbc.queryForObject("SELECT count(*) FROM study_events WHERE user_id = ?", Integer.class, userId);
    }

    private int learnedItemCount(long userId) {
        return jdbc.queryForObject("SELECT count(*) FROM user_learned_items WHERE user_id = ?", Integer.class, userId);
    }

    /** Thống kê theo ngày nghiệp vụ (Asia/Ho_Chi_Minh), khớp cách service ghi. */
    private int dailyStat(String column, long userId) {
        return jdbc.query("SELECT " + column + " FROM user_daily_stats WHERE user_id = ? AND stat_date = ?",
                rs -> rs.next() ? rs.getInt(1) : 0, userId, LocalDate.now(clock));
    }

    private EnrollmentStatus enrollmentStatus(long courseId, long userId) {
        return EnrollmentStatus.valueOf(jdbc.queryForObject(
                "SELECT status FROM course_enrollments WHERE course_id = ? AND user_id = ? AND deleted = FALSE",
                String.class, courseId, userId));
    }

    private int courseProgressPercent(long courseId) {
        return progressService.getMyProgressForCourse(courseId).getProgressPercent().intValue();
    }
}
