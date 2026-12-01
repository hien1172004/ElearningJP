package com.jp.elearningjp.scenario;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jp.elearningjp.dto.request.curriculum.CourseCreateRequest;
import com.jp.elearningjp.dto.request.curriculum.LessonCreateRequest;
import com.jp.elearningjp.dto.request.curriculum.QuizAnswerItem;
import com.jp.elearningjp.dto.request.curriculum.QuizOptionRequest;
import com.jp.elearningjp.dto.request.curriculum.QuizQuestionCreateRequest;
import com.jp.elearningjp.dto.request.curriculum.QuizSubmitRequest;
import com.jp.elearningjp.dto.response.curriculum.LessonQuizResponse;
import com.jp.elearningjp.dto.response.curriculum.QuizQuestionResponse;
import com.jp.elearningjp.dto.response.curriculum.QuizSubmitResponse;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.service.curriculum.CourseEditLockService;
import com.jp.elearningjp.service.curriculum.CourseReviewService;
import com.jp.elearningjp.service.curriculum.CourseService;
import com.jp.elearningjp.service.curriculum.EnrollmentService;
import com.jp.elearningjp.service.curriculum.LessonService;
import com.jp.elearningjp.service.curriculum.ProgressService;
import com.jp.elearningjp.service.curriculum.QuizService;
import com.jp.elearningjp.shared.enums.JlptLevel;
import com.jp.elearningjp.shared.enums.ProgressStatus;
import com.jp.elearningjp.shared.enums.QuizQuestionType;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Scenario A4 — làm quiz cuối bài và hoàn thành bài.
 *
 * <pre>
 * ADMIN soạn quiz (3 câu: 2 trắc nghiệm gắn từ vựng + 1 điền chỗ trống) → lưu phiên bản → xuất bản
 * học viên: lấy đề (KHÔNG lộ đáp án) → chưa qua quiz thì chưa hoàn thành được bài
 *   → nộp thiếu điểm (không đạt, lộ đáp án đúng sau khi nộp) → nộp đủ (đạt, bài + khóa COMPLETED)
 *   → nộp lại điểm thấp không làm mất điểm cao nhất / không rút lại hoàn thành
 * mỗi câu gắn từ vựng đồng bộ sang SRS (đúng → GOOD, sai → AGAIN)
 * </pre>
 *
 * Quiz học viên làm là bản snapshot đã xuất bản. Cần Docker.
 */
class QuizSubmissionScenarioTest extends ScenarioTestBase {

    @Autowired CourseService courseService;
    @Autowired LessonService lessonService;
    @Autowired CourseReviewService courseReviewService;
    @Autowired CourseEditLockService lockService;
    @Autowired EnrollmentService enrollmentService;
    @Autowired ProgressService progressService;
    @Autowired QuizService quizService;
    @Autowired ObjectMapper objectMapper;

    private static final String Q1 = "Câu 1 - nghĩa của từ thứ nhất";
    private static final String Q2 = "Câu 2 - nghĩa của từ thứ hai";
    private static final String Q3 = "Câu 3 - gõ cách đọc";

    @Test
    @DisplayName("Đề không lộ đáp án; chưa qua quiz thì chưa hoàn thành bài; nộp thiếu điểm lộ đáp án đúng; nộp đủ thì bài và khóa COMPLETED")
    void studentWorksThroughQuizUntilLessonCompletes() throws Exception {
        QuizCourse c = setUp();
        long studentId = createStudent("lam-quiz");
        loginAs(studentId);
        enrollmentService.enrollInCourse(c.courseId());

        // 1. Đề cho học viên: đủ 3 câu, điểm chuẩn 80%, tuyệt đối không có đáp án đúng
        LessonQuizResponse quiz = quizService.getLessonQuiz(c.lessonId());
        assertThat(quiz.getTotalQuestions()).isEqualTo(3);
        assertThat(quiz.getPassingScorePercent()).isEqualTo(80);
        assertThat(objectMapper.writeValueAsString(quiz)).doesNotContain("orrect", "たべる");

        // 2. Chưa qua quiz thì không đánh dấu hoàn thành bài được
        assertErrorCode(() -> progressService.completeLesson(c.lessonId()), ErrorCode.CANNOT_COMPLETE_LESSON);

        // 3. Nộp 2/3 (câu 2 sai): không đạt, bài chưa hoàn thành, đáp án đúng chỉ lộ sau khi nộp
        QuizSubmitResponse failed = quizService.submitQuiz(c.lessonId(), submit(
                choose(question(quiz, Q1), 1), choose(question(quiz, Q2), 2), typed(question(quiz, Q3), "たべる")));
        assertThat(failed.getCorrectCount()).isEqualTo(2);
        assertThat(failed.getScorePercent()).isEqualByComparingTo(new BigDecimal("66.7"));
        assertThat(failed.isPassed()).isFalse();
        assertThat(failed.getLessonStatus()).isNotEqualTo(ProgressStatus.COMPLETED);
        assertThat(failed.getDetails().stream().filter(d -> Q2.equals(d.getQuestionText())).findFirst().orElseThrow()
                .getCorrectOptionText()).isEqualTo("Lựa chọn A");
        assertThat(progressStatus(studentId, c.lessonId())).isNotEqualTo("COMPLETED");

        // 4. Mỗi câu gắn từ vựng đồng bộ sang SRS: câu đúng → GOOD, câu sai → AGAIN (câu gõ chữ không gắn từ → không có thẻ)
        assertThat(srsRatings(studentId)).containsExactly("GOOD", "AGAIN");

        // 5. Nộp đủ 3/3: đạt, bài hoàn thành, khóa 1 bài nên COMPLETED theo
        QuizSubmitResponse passed = quizService.submitQuiz(c.lessonId(), submit(
                choose(question(quiz, Q1), 1), choose(question(quiz, Q2), 1), typed(question(quiz, Q3), "たべる")));
        assertThat(passed.getScorePercent()).isEqualByComparingTo(new BigDecimal("100.0"));
        assertThat(passed.isPassed()).isTrue();
        assertThat(passed.getLessonStatus()).isEqualTo(ProgressStatus.COMPLETED);
        assertThat(progressStatus(studentId, c.lessonId())).isEqualTo("COMPLETED");
        assertThat(enrollmentStatus(c.courseId(), studentId)).isEqualTo("COMPLETED");
        assertThat(srsRatings(studentId)).containsExactly("GOOD", "AGAIN", "GOOD", "GOOD");

        // 6. Nộp lại điểm thấp: giữ điểm cao nhất, không rút lại hoàn thành; hoàn thành thủ công cũng bị từ chối
        QuizSubmitResponse retake = quizService.submitQuiz(c.lessonId(), submit(
                choose(question(quiz, Q1), 2), choose(question(quiz, Q2), 2), typed(question(quiz, Q3), "sai")));
        assertThat(retake.isPassed()).isFalse();
        assertThat(retake.getBestScore()).isEqualByComparingTo(new BigDecimal("100.0"));
        assertThat(retake.getLessonStatus()).isEqualTo(ProgressStatus.COMPLETED);
        assertErrorCode(() -> progressService.completeLesson(c.lessonId()), ErrorCode.PROGRESS_ALREADY_COMPLETED);
    }

    @Test
    @DisplayName("Người chưa đăng ký khóa không xem được đề hay nộp bài và không để lại thẻ SRS / tiến độ")
    void notEnrolledStudentCannotTakeTheQuiz() {
        QuizCourse c = setUp();
        long outsiderId = createStudent("chua-dang-ky");
        loginAs(outsiderId);

        assertThatThrownBy(() -> quizService.getLessonQuiz(c.lessonId())).isInstanceOf(AppException.class);
        assertThatThrownBy(() -> quizService.submitQuiz(c.lessonId(), submit(typed(1L, "x"))))
                .isInstanceOf(AppException.class);

        assertThat(srsRatings(outsiderId)).isEmpty();
        assertThat(progressStatus(outsiderId, c.lessonId())).isNull();
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    private record QuizCourse(long courseId, long lessonId) {
    }

    /**
     * Khóa đã xuất bản với 1 bài có quiz 3 câu (điểm chuẩn mặc định 80% → phải đúng cả 3 câu).
     * Câu 1, 2 là trắc nghiệm (đáp án đúng là key 1) gắn với 2 từ vựng có sẵn trong DB; câu 3 điền chỗ trống.
     */
    private QuizCourse setUp() {
        long adminId = createAdmin("admin-quiz");
        List<Long> vocabIds = jdbc.queryForList("SELECT id FROM vocabulary WHERE deleted = FALSE ORDER BY id LIMIT 2", Long.class);
        assertThat(vocabIds).as("DB cần có sẵn từ vựng (seed JLPT)").hasSize(2);

        loginAsAdmin(adminId);
        long courseId = courseService.createCourse(CourseCreateRequest.builder()
                .title("Khóa scenario quiz " + System.nanoTime()).jlptLevel(JlptLevel.N5).published(false).build()).getId();
        lockService.acquire(courseId);
        long lessonId = lessonService.createLesson(courseId, LessonCreateRequest.builder().title("Bài có quiz").build()).getId();
        quizService.addQuestionToLesson(lessonId, choiceQuestion(Q1, vocabIds.get(0)));
        quizService.addQuestionToLesson(lessonId, choiceQuestion(Q2, vocabIds.get(1)));
        quizService.addQuestionToLesson(lessonId, QuizQuestionCreateRequest.builder()
                .questionText(Q3).questionType(QuizQuestionType.FILL_IN_THE_BLANK).correctTextAnswer("たべる").build());
        courseReviewService.saveVersion(courseId);
        courseService.publishCourse(courseId, true);
        return new QuizCourse(courseId, lessonId);
    }

    private static QuizQuestionCreateRequest choiceQuestion(String text, long vocabId) {
        return QuizQuestionCreateRequest.builder()
                .questionText(text)
                .questionType(QuizQuestionType.MULTIPLE_CHOICE)
                .vocabId(vocabId)
                .options(List.of(
                        QuizOptionRequest.builder().optionKey((short) 1).optionText("Lựa chọn A").correct(true).build(),
                        QuizOptionRequest.builder().optionKey((short) 2).optionText("Lựa chọn B").correct(false).build()))
                .build();
    }

    private static QuizQuestionResponse question(LessonQuizResponse quiz, String text) {
        return quiz.getQuestions().stream().filter(q -> text.equals(q.getQuestionText())).findFirst()
                .orElseThrow(() -> new AssertionError("Không có câu '" + text + "'"));
    }

    private static QuizAnswerItem choose(QuizQuestionResponse question, int optionKey) {
        return QuizAnswerItem.builder().questionId(question.getId())
                .selectedOptionId(question.getOptions().stream().filter(o -> o.getOptionKey() == optionKey).findFirst()
                        .orElseThrow().getId())
                .build();
    }

    private static QuizAnswerItem typed(QuizQuestionResponse question, String text) {
        return typed(question.getId(), text);
    }

    private static QuizAnswerItem typed(long questionId, String text) {
        return QuizAnswerItem.builder().questionId(questionId).textAnswer(text).build();
    }

    private static QuizSubmitRequest submit(QuizAnswerItem... answers) {
        return QuizSubmitRequest.builder().answers(List.of(answers)).build();
    }

    private static void assertErrorCode(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call)
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(expected);
    }

    // ------------------------------------------------------------------ đọc kết quả

    private String progressStatus(long userId, long lessonId) {
        return jdbc.query("SELECT status FROM user_lesson_progress WHERE user_id = ? AND lesson_id = ?",
                rs -> rs.next() ? rs.getString(1) : null, userId, lessonId);
    }

    private String enrollmentStatus(long courseId, long userId) {
        return jdbc.queryForObject(
                "SELECT status FROM course_enrollments WHERE course_id = ? AND user_id = ? AND deleted = FALSE",
                String.class, courseId, userId);
    }

    private List<String> srsRatings(long userId) {
        return jdbc.queryForList("SELECT rating FROM srs_review_logs WHERE user_id = ? ORDER BY id", String.class, userId);
    }
}
