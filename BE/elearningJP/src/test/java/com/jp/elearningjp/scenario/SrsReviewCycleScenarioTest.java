package com.jp.elearningjp.scenario;

import com.jp.elearningjp.config.SrsProperties;
import com.jp.elearningjp.dto.request.srs.SrsBatchCreateRequest;
import com.jp.elearningjp.dto.request.srs.SrsItemCreateRequest;
import com.jp.elearningjp.dto.request.srs.SrsReviewRequest;
import com.jp.elearningjp.dto.response.srs.SrsDueItemResponse;
import com.jp.elearningjp.dto.response.srs.SrsReviewResultResponse;
import com.jp.elearningjp.dto.response.srs.SrsStatsResponse;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.service.srs.Sm2Algorithm;
import com.jp.elearningjp.service.srs.SrsArchiveScheduler;
import com.jp.elearningjp.service.srs.SrsService;
import com.jp.elearningjp.shared.enums.SrsRating;
import com.jp.elearningjp.shared.enums.SrsStatus;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Scenario A6 — vòng đời ôn tập SRS (SM-2).
 *
 * <pre>
 * thêm thẻ (trùng bị từ chối) → ôn thẻ (AGAIN / GOOD / EASY đổi lịch, độ khó, trạng thái đúng hướng)
 *   → job lưu trữ chạy: thẻ quá hạn lâu → ARCHIVED, thẻ mới (NEW) không bị đụng
 *   → thẻ lưu trữ không ôn được, không nằm trong hàng ôn; khôi phục / thêm lại thì học lại từ đầu
 * hạn mức thẻ mới mỗi ngày giới hạn số thẻ NEW đưa vào hàng ôn
 * </pre>
 *
 * Thời gian trôi qua được mô phỏng bằng cách lùi {@code next_review_at} trong DB (không chờ thật). Cần Docker.
 */
class SrsReviewCycleScenarioTest extends ScenarioTestBase {

    @Autowired SrsService srsService;
    @Autowired SrsArchiveScheduler archiveScheduler;
    @Autowired SrsProperties srsProperties;

    @Test
    @DisplayName("Thêm thẻ rồi ôn: thẻ trùng bị từ chối; AGAIN hạ độ dễ, EASY giãn lịch hơn GOOD; thẻ rời trạng thái NEW và có nhật ký ôn")
    void addingAndReviewingCardsUpdatesTheSchedule() {
        long userId = createStudent("on-tap");
        List<Long> vocab = vocabIds(3);
        long goodCard = add(userId, vocab.get(0));
        long againCard = add(userId, vocab.get(1));
        long easyCard = add(userId, vocab.get(2));

        // 1. Thêm: trùng bị từ chối, thiếu đối tượng bị từ chối
        assertErrorCode(() -> srsService.addItem(userId, item(vocab.get(0))), ErrorCode.SRS_ITEM_ALREADY_EXISTS);
        assertErrorCode(() -> srsService.addItem(userId, new SrsItemCreateRequest()), ErrorCode.INVALID_SRS_REQUEST);
        SrsStatsResponse before = srsService.getStatistics(userId);
        assertThat(before.getTotalItems()).isEqualTo(3);
        assertThat(before.getNewCount()).isEqualTo(3);
        assertThat(srsService.getDueCards(userId, 10)).extracting(SrsDueItemResponse::getSrsItemId)
                .containsExactlyInAnyOrder(goodCard, againCard, easyCard);

        // 2. Ôn 3 thẻ với 3 mức đánh giá
        SrsReviewResultResponse good = srsService.reviewCard(userId, goodCard, review(SrsRating.GOOD));
        SrsReviewResultResponse again = srsService.reviewCard(userId, againCard, review(SrsRating.AGAIN));
        SrsReviewResultResponse easy = srsService.reviewCard(userId, easyCard, review(SrsRating.EASY));

        assertThat(good.getNewStatus()).isNotEqualTo(SrsStatus.NEW);
        assertThat(again.getNewEf()).isLessThan(again.getPreviousEf());          // quên → thẻ khó hơn
        assertThat(again.getNewEf()).isGreaterThanOrEqualTo(Sm2Algorithm.MIN_EF); // nhưng không dưới ngưỡng
        assertThat(easy.getNewInterval()).isGreaterThanOrEqualTo(good.getNewInterval()); // dễ → giãn lịch hơn
        assertThat(good.getNextReviewAt()).isAfter(java.time.Instant.now().minusSeconds(5));

        // 3. Thẻ đã ôn không còn là thẻ mới; mỗi lần ôn có 1 dòng nhật ký đúng mức đánh giá
        SrsStatsResponse after = srsService.getStatistics(userId);
        assertThat(after.getNewCount()).isZero();
        assertThat(reviewLogRatings(userId)).containsExactly("GOOD", "AGAIN", "EASY");
        assertThat(cardColumn(goodCard, "introduced_at")).isNotNull();
    }

    @Test
    @DisplayName("Job lưu trữ: thẻ ôn quá hạn lâu → ARCHIVED (thẻ NEW không bị đụng); thẻ lưu trữ không ôn / không nằm trong hàng ôn; khôi phục và thêm lại thì học lại từ đầu")
    void overdueCardsGetArchivedAndCanBeRestored() {
        long userId = createStudent("luu-tru");
        long otherUserId = createStudent("nguoi-khac");
        List<Long> vocab = vocabIds(3);
        long overdueCard = add(userId, vocab.get(0));
        long freshCard = add(userId, vocab.get(1));
        long reviewedCard = add(userId, vocab.get(2));
        srsService.reviewCard(userId, overdueCard, review(SrsRating.GOOD));
        srsService.reviewCard(userId, reviewedCard, review(SrsRating.GOOD));

        // 1. Mô phỏng 40 ngày trôi qua với 1 thẻ đang ôn, và 1 thẻ NEW cũng "quá hạn" từ lâu
        int archiveAfterDays = srsProperties.getArchiveAfterDays();
        jdbc.update("UPDATE srs_items SET status = 'REVIEWING', interval_days = 10, "
                + "next_review_at = now() - make_interval(days => ?) WHERE id = ?", archiveAfterDays + 10, overdueCard);
        jdbc.update("UPDATE srs_items SET next_review_at = now() - make_interval(days => ?) WHERE id = ?",
                archiveAfterDays + 10, freshCard);

        archiveScheduler.archiveOverdueCards();

        assertThat(cardColumn(overdueCard, "status")).isEqualTo("ARCHIVED");
        assertThat(cardColumn(freshCard, "status")).isEqualTo("NEW");           // thẻ mới chờ không phải lỗi người học
        assertThat(cardColumn(reviewedCard, "status")).isNotEqualTo("ARCHIVED"); // chưa quá hạn

        // 2. Thẻ lưu trữ: không nằm trong hàng ôn, không ôn được, thống kê ghi nhận
        assertThat(srsService.getDueCards(userId, 10)).extracting(SrsDueItemResponse::getSrsItemId)
                .doesNotContain(overdueCard);
        assertErrorCode(() -> srsService.reviewCard(userId, overdueCard, review(SrsRating.GOOD)), ErrorCode.SRS_ITEM_ARCHIVED);
        assertThat(srsService.getStatistics(userId).getArchivedCount()).isEqualTo(1);

        // 3. Khôi phục → học lại từ đầu (NEW, độ dễ về mặc định, lịch về 0)
        srsService.restoreItem(userId, overdueCard);
        assertThat(cardColumn(overdueCard, "status")).isEqualTo("NEW");
        assertThat(new BigDecimal(cardColumn(overdueCard, "ease_factor").toString()))
                .isEqualByComparingTo(Sm2Algorithm.DEFAULT_EF);
        assertThat(cardColumn(overdueCard, "interval_days")).isEqualTo(0);
        assertThat(srsService.getDueCards(userId, 10)).extracting(SrsDueItemResponse::getSrsItemId)
                .contains(overdueCard);

        // 4. Tự lưu trữ rồi thêm lại đúng từ đó: kích hoạt lại thẻ cũ, không tạo thẻ trùng
        srsService.archiveItem(userId, overdueCard);
        assertThat(cardColumn(overdueCard, "status")).isEqualTo("ARCHIVED");
        assertThat(srsService.addItem(userId, item(vocab.get(0))).getSrsItemId()).isEqualTo(overdueCard);
        assertThat(cardColumn(overdueCard, "status")).isEqualTo("NEW");

        // 5. Thẻ của người khác thì không ôn / lưu trữ được
        assertErrorCode(() -> srsService.reviewCard(otherUserId, overdueCard, review(SrsRating.GOOD)), ErrorCode.SRS_ITEM_NOT_FOUND);
        assertErrorCode(() -> srsService.archiveItem(otherUserId, overdueCard), ErrorCode.SRS_ITEM_NOT_FOUND);
    }

    @Test
    @DisplayName("Hạn mức thẻ mới mỗi ngày: hàng ôn chỉ nhận đủ hạn mức thẻ NEW; ôn một thẻ mới thì hạn mức hôm nay giảm 1")
    void dailyNewCardQuotaLimitsTheQueue() {
        long userId = createStudent("han-muc");
        int quota = srsProperties.getNewCardsPerDay();
        List<Long> vocab = vocabIds(quota + 5);
        assertThat(srsService.batchAdd(userId, SrsBatchCreateRequest.builder().vocabIds(vocab).build())).isEqualTo(quota + 5);

        assertThat(srsService.getDueCards(userId, 100)).hasSize(quota);
        assertThat(srsService.getStatistics(userId).getNewTodayCount()).isEqualTo(quota);

        long first = srsService.getDueCards(userId, 1).get(0).getSrsItemId();
        srsService.reviewCard(userId, first, review(SrsRating.GOOD));

        assertThat(srsService.getStatistics(userId).getNewTodayCount()).isEqualTo(quota - 1);
        assertThat(srsService.getStatistics(userId).getNewCount()).isEqualTo(quota + 4);
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    /** Từ vựng có sẵn trong DB (seed JLPT). */
    private List<Long> vocabIds(int count) {
        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM vocabulary WHERE deleted = FALSE ORDER BY id LIMIT ?", Long.class, count);
        assertThat(ids).as("DB cần có sẵn ít nhất %d từ vựng (seed JLPT)", count).hasSize(count);
        return ids;
    }

    private long add(long userId, long vocabId) {
        return srsService.addItem(userId, item(vocabId)).getSrsItemId();
    }

    private static SrsItemCreateRequest item(long vocabId) {
        SrsItemCreateRequest request = new SrsItemCreateRequest();
        request.setVocabId(vocabId);
        return request;
    }

    private static SrsReviewRequest review(SrsRating rating) {
        SrsReviewRequest request = new SrsReviewRequest();
        request.setRating(rating);
        return request;
    }

    private static void assertErrorCode(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call)
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(expected);
    }

    // ------------------------------------------------------------------ đọc kết quả

    private Object cardColumn(long cardId, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM srs_items WHERE id = ?", Object.class, cardId);
    }

    private List<String> reviewLogRatings(long userId) {
        return jdbc.queryForList("SELECT rating FROM srs_review_logs WHERE user_id = ? ORDER BY id", String.class, userId);
    }
}
