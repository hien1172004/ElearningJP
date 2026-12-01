package com.jp.elearningjp.scenario;

import com.jp.elearningjp.dto.request.exam.ImportExamRequest;
import com.jp.elearningjp.dto.request.exam.ImportExamRequest.ImportOptionRequest;
import com.jp.elearningjp.dto.request.exam.ImportExamRequest.ImportQuestionRequest;
import com.jp.elearningjp.dto.request.exam.ImportExamRequest.ImportSectionRequest;
import com.jp.elearningjp.dto.request.exam.PublishExamRequest;
import com.jp.elearningjp.dto.request.exam.SaveAnswerRequest;
import com.jp.elearningjp.dto.request.exam.StartExamRequest;
import com.jp.elearningjp.dto.request.exam.SubmitExamRequest;
import com.jp.elearningjp.dto.request.exam.UpdateQuestionInlineRequest;
import com.jp.elearningjp.dto.response.exam.ExamResultResponse;
import com.jp.elearningjp.dto.response.exam.ExamTakingResponse;
import com.jp.elearningjp.dto.response.exam.LeaderboardItemResponse;
import com.jp.elearningjp.dto.response.exam.TakingOptionResponse;
import com.jp.elearningjp.dto.response.exam.TakingQuestionResponse;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.service.exam.AdminExamService;
import com.jp.elearningjp.service.exam.ExamAttemptService;
import com.jp.elearningjp.service.exam.ExamService;
import com.jp.elearningjp.shared.enums.AttemptStatus;
import com.jp.elearningjp.shared.enums.AttemptType;
import com.jp.elearningjp.shared.enums.JlptLevel;
import com.jp.elearningjp.shared.enums.SessionType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Scenario A5 + B7 — thi thử JLPT và đính chính đáp án.
 *
 * <pre>
 * A5: ADMIN tạo đề (nháp) → xuất bản (phiên bản 1) → học viên bắt đầu, lưu đáp án, nộp → điểm, lịch sử, bảng xếp hạng
 * B7: ADMIN đính chính đáp án một câu → chấm lại KHÔNG đổi gì khi chưa phát hành bản mới
 *     → phát hành phiên bản 2 → chấm lại: điểm đổi theo đáp án mới, lượt thi vẫn gắn phiên bản 1,
 *       bảng xếp hạng đảo thứ tự, học viên được thông báo
 * </pre>
 *
 * Điểm cần kiểm tra là chỗ nối giữa bản nháp, bản phát hành (snapshot), lượt thi đã nộp, chấm lại, cache xếp hạng
 * và thông báo. Cần Docker.
 */
class ExamAttemptAndRegradeScenarioTest extends ScenarioTestBase {

    @Autowired AdminExamService adminExamService;
    @Autowired ExamAttemptService examAttemptService;
    @Autowired ExamService examService;

    @Test
    @DisplayName("A5: đề nháp không làm được; xuất bản rồi học viên làm bài, nộp, xem kết quả / lịch sử; người khác không xem được lượt của mình")
    void studentTakesPublishedExam() {
        long adminId = createAdmin("admin-de");
        long studentId = createStudent("thi-sinh");
        long otherId = createStudent("nguoi-khac");
        long examId = importExamWithThreeQuestions(adminId);

        // 1. Đề nháp: học viên không bắt đầu được
        assertThatThrownBy(() -> examAttemptService.startExam(examId, studentId, fullExam()))
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(ErrorCode.EXAM_NOT_PUBLISHED);

        // 2. ADMIN xuất bản → phiên bản 1
        loginAsAdmin(adminId);
        adminExamService.publishExam(examId, PublishExamRequest.builder().changelog("Bản đầu").build());

        // 3. Học viên bắt đầu, lưu 1 đáp án giữa chừng (đáp án đúng key 1 mọi câu), rồi nộp đủ
        ExamTakingResponse taking = examAttemptService.startExam(examId, studentId, fullExam());
        assertThat(questionsOf(taking)).hasSize(3);
        TakingQuestionResponse q1 = question(taking, "Câu 1");
        examAttemptService.saveAnswer(taking.getAttemptId(), studentId, answer(q1, 1));
        assertThat(examAttemptService.getTaking(taking.getAttemptId(), studentId).getSavedAnswers())
                .containsEntry(q1.getId(), option(q1, 1).getId());

        ExamResultResponse result = examAttemptService.submitExam(taking.getAttemptId(), studentId,
                submit(answer(question(taking, "Câu 1"), 1), answer(question(taking, "Câu 2"), 1),
                        answer(question(taking, "Câu 3"), 2)));

        assertThat(result.getStatus()).isEqualTo(AttemptStatus.SUBMITTED);
        assertThat(result.getTotalRawScore()).isEqualByComparingTo(new BigDecimal("2"));
        assertThat(result.getPublishedVersionNo()).isEqualTo(1);
        assertThat(examAttemptService.getResult(taking.getAttemptId(), studentId).getTotalRawScore())
                .isEqualByComparingTo(new BigDecimal("2"));

        // 4. Lịch sử có lượt vừa nộp; lượt đã nộp không làm lại / lưu thêm được
        assertThat(examAttemptService.getMyHistory(studentId, PageRequest.of(0, 10)).getContent())
                .extracting(h -> h.getAttemptId()).containsExactly(taking.getAttemptId());
        assertThatThrownBy(() -> examAttemptService.saveAnswer(taking.getAttemptId(), studentId, answer(q1, 2)))
                .isInstanceOf(AppException.class);

        // 5. Người khác không đọc được kết quả của lượt này
        assertThatThrownBy(() -> examAttemptService.getResult(taking.getAttemptId(), otherId))
                .isInstanceOf(AppException.class);
    }

    @Test
    @DisplayName("B7: đính chính đáp án — chấm lại chỉ áp dụng bản đã phát hành; điểm, xếp hạng và thông báo đổi theo, lượt thi giữ phiên bản cũ")
    void correctingAnswerAndRegradingUpdatesScoresRankingAndNotifies() {
        long adminId = createAdmin("admin-dinh-chinh");
        long studentA = createStudent("thi-sinh-a");
        long studentB = createStudent("thi-sinh-b");
        long examId = importExamWithThreeQuestions(adminId);
        loginAsAdmin(adminId);
        adminExamService.publishExam(examId, PublishExamRequest.builder().changelog("Bản đầu").build());

        // A trả lời key 1 cả 3 câu (đúng hết); B trả lời Câu 1 key 2 (sai), còn lại đúng
        ExamTakingResponse takingA = examAttemptService.startExam(examId, studentA, fullExam());
        ExamResultResponse resultA = examAttemptService.submitExam(takingA.getAttemptId(), studentA,
                submit(answer(question(takingA, "Câu 1"), 1), answer(question(takingA, "Câu 2"), 1),
                        answer(question(takingA, "Câu 3"), 1)));
        ExamTakingResponse takingB = examAttemptService.startExam(examId, studentB, fullExam());
        ExamResultResponse resultB = examAttemptService.submitExam(takingB.getAttemptId(), studentB,
                submit(answer(question(takingB, "Câu 1"), 2), answer(question(takingB, "Câu 2"), 1),
                        answer(question(takingB, "Câu 3"), 1)));

        assertThat(resultA.getTotalRawScore()).isEqualByComparingTo("3");
        assertThat(resultB.getTotalRawScore()).isEqualByComparingTo("2");
        assertThat(rank(studentA)).isLessThan(rank(studentB)); // điền cache bảng xếp hạng

        // 1. ADMIN đính chính Câu 1: đáp án đúng là key 2 — mới chỉ sửa bản nháp
        long q1Id = question(takingA, "Câu 1").getId();
        adminExamService.updateQuestionInline(examId, q1Id,
                UpdateQuestionInlineRequest.builder().correctOptionKey((short) 2).build());

        // 2. Chấm lại khi CHƯA phát hành bản mới: đáp án lấy từ bản đã phát hành → điểm không đổi
        adminExamService.regradeExam(examId);
        assertThat(examAttemptService.getResult(takingA.getAttemptId(), studentA).getTotalRawScore())
                .isEqualByComparingTo("3");
        assertThat(examAttemptService.getResult(takingB.getAttemptId(), studentB).getTotalRawScore())
                .isEqualByComparingTo("2");

        // 3. Phát hành phiên bản 2 rồi chấm lại: A mất điểm Câu 1, B được điểm
        adminExamService.publishExam(examId, PublishExamRequest.builder().changelog("Đính chính câu 1").build());
        assertThat(adminExamService.regradeExam(examId)).isEqualTo(2);

        ExamResultResponse regradedA = examAttemptService.getResult(takingA.getAttemptId(), studentA);
        ExamResultResponse regradedB = examAttemptService.getResult(takingB.getAttemptId(), studentB);
        assertThat(regradedA.getTotalRawScore()).isEqualByComparingTo("2");
        assertThat(regradedB.getTotalRawScore()).isEqualByComparingTo("3");
        // Lượt thi vẫn gắn đúng phiên bản đề mà học viên đã làm
        assertThat(regradedA.getPublishedVersionNo()).isEqualTo(1);
        assertThat(regradedB.getPublishedVersionNo()).isEqualTo(1);

        // 4. Bảng xếp hạng đảo thứ tự ngay (cache bị xóa khi chấm lại)
        assertThat(rank(studentB)).isLessThan(rank(studentA));

        // 5. Học viên có lượt đã nộp được thông báo đính chính; chấm lại lần đầu (chưa đổi gì) cũng đã báo → 2 lần
        assertThat(examResultNotificationCount(studentA)).isEqualTo(2);
        assertThat(examResultNotificationCount(studentB)).isEqualTo(2);
    }

    @Test
    @DisplayName("Quá giờ: không lưu thêm đáp án; nộp muộn vẫn chấm bằng đáp án đã lưu, thời gian làm bài không vượt thời lượng đề")
    void lateAttemptKeepsOnlyAnswersSavedBeforeDeadline() {
        long adminId = createAdmin("admin-qua-gio");
        long studentId = createStudent("nop-muon");
        long examId = importExamWithThreeQuestions(adminId);
        loginAsAdmin(adminId);
        adminExamService.publishExam(examId, PublishExamRequest.builder().changelog("Bản đầu").build());

        // 1. Bắt đầu: thời lượng server lưu không ngắn hơn đồng hồ FE (tổng các phần, phần thiếu tính 30 phút)
        ExamTakingResponse taking = examAttemptService.startExam(examId, studentId, fullExam());
        int minutes = jdbc.queryForObject(
                "SELECT target_duration_minutes FROM exam_attempts WHERE id = ?", Integer.class, taking.getAttemptId());
        assertThat(minutes).isGreaterThanOrEqualTo(taking.getSections().stream()
                .mapToInt(s -> s.getDurationMinutes() != null ? s.getDurationMinutes() : 30).sum());

        // 2. Lưu 1 đáp án đúng trước hạn, rồi lùi giờ bắt đầu quá thời lượng + 2 phút bù trễ
        examAttemptService.saveAnswer(taking.getAttemptId(), studentId, answer(question(taking, "Câu 1"), 1));
        jdbc.update("UPDATE exam_attempts SET started_at = started_at - make_interval(mins => ?) WHERE id = ?",
                minutes + 3, taking.getAttemptId());

        // 3. Quá giờ: gọi API lưu đáp án trực tiếp bị chặn
        assertThatThrownBy(() -> examAttemptService.saveAnswer(taking.getAttemptId(), studentId,
                answer(question(taking, "Câu 2"), 1)))
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(ErrorCode.EXAM_TIME_EXPIRED);

        // 4. Nộp muộn kèm 2 đáp án đúng mới: vẫn chấm nhưng chỉ tính câu đã lưu trước hạn
        ExamResultResponse result = examAttemptService.submitExam(taking.getAttemptId(), studentId,
                submit(answer(question(taking, "Câu 2"), 1), answer(question(taking, "Câu 3"), 1)));
        assertThat(result.getStatus()).isEqualTo(AttemptStatus.SUBMITTED);
        assertThat(result.getTotalRawScore()).isEqualByComparingTo(BigDecimal.ONE);
        assertThat(result.getTimeSpentSeconds()).isEqualTo(minutes * 60);
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    /** Đề N5 nháp: 2 câu từ vựng + 1 câu nghe, mỗi câu 2 đáp án, đáp án đúng là key 1. */
    private long importExamWithThreeQuestions(long adminId) {
        String title = "Đề scenario " + UUID.randomUUID();
        return adminExamService.importExam(ImportExamRequest.builder()
                .title(title)
                .jlptLevel(JlptLevel.N5)
                .sections(List.of(
                        section(SessionType.VOCABULARY, "Từ vựng", "Câu 1", "Câu 2"),
                        section(SessionType.LISTENING, "Nghe hiểu", "Câu 3")))
                .build(), adminId);
    }

    private static ImportSectionRequest section(SessionType type, String title, String... questionTexts) {
        return ImportSectionRequest.builder()
                .sessionType(type)
                .sectionTitle(title)
                .questions(java.util.Arrays.stream(questionTexts).map(ExamAttemptAndRegradeScenarioTest::question).toList())
                .build();
    }

    private static ImportQuestionRequest question(String text) {
        return ImportQuestionRequest.builder()
                .questionText(text)
                .options(List.of(
                        ImportOptionRequest.builder().optionKey((short) 1).optionText("A").isCorrect(true).build(),
                        ImportOptionRequest.builder().optionKey((short) 2).optionText("B").isCorrect(false).build()))
                .build();
    }

    private static StartExamRequest fullExam() {
        return StartExamRequest.builder().attemptType(AttemptType.FULL_EXAM).build();
    }

    private static SubmitExamRequest submit(SaveAnswerRequest... answers) {
        return SubmitExamRequest.builder().answers(List.of(answers)).build();
    }

    private static SaveAnswerRequest answer(TakingQuestionResponse question, int optionKey) {
        return SaveAnswerRequest.builder()
                .questionId(question.getId())
                .selectedOptionId(option(question, optionKey).getId())
                .build();
    }

    // ------------------------------------------------------------------ đọc kết quả

    private static List<TakingQuestionResponse> questionsOf(ExamTakingResponse taking) {
        return taking.getSections().stream().flatMap(s -> s.getQuestions().stream()).toList();
    }

    private static TakingQuestionResponse question(ExamTakingResponse taking, String text) {
        return questionsOf(taking).stream().filter(q -> text.equals(q.getQuestionText())).findFirst()
                .orElseThrow(() -> new AssertionError("Không có câu '" + text + "' trong đề"));
    }

    private static TakingOptionResponse option(TakingQuestionResponse question, int optionKey) {
        return question.getOptions().stream().filter(o -> o.getOptionKey() == optionKey).findFirst()
                .orElseThrow(() -> new AssertionError("Không có đáp án key " + optionKey));
    }

    /** Thứ hạng của user trong bảng xếp hạng N5 toàn thời gian (chỉ so sánh tương đối giữa 2 user của test). */
    private int rank(long userId) {
        List<LeaderboardItemResponse> rankings = examService.getLeaderboard(JlptLevel.N5, "ALL", null).getRankings();
        for (int i = 0; i < rankings.size(); i++) {
            if (rankings.get(i).getUserId().equals(userId)) {
                return i;
            }
        }
        throw new AssertionError("User " + userId + " không có trong bảng xếp hạng");
    }

    private int examResultNotificationCount(long userId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'EXAM_RESULT'", Integer.class, userId);
    }
}
