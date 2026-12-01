package com.jp.elearningjp.scenario;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jp.elearningjp.dto.request.exam.ImportExamRequest;
import com.jp.elearningjp.dto.request.exam.ImportExamRequest.ImportOptionRequest;
import com.jp.elearningjp.dto.request.exam.ImportExamRequest.ImportQuestionRequest;
import com.jp.elearningjp.dto.request.exam.ImportExamRequest.ImportSectionRequest;
import com.jp.elearningjp.dto.request.exam.StartExamRequest;
import com.jp.elearningjp.dto.request.subscription.ApplyCouponRequest;
import com.jp.elearningjp.dto.request.subscription.CreatePaymentOrderRequest;
import com.jp.elearningjp.dto.request.subscription.PayosWebhookRequest;
import com.jp.elearningjp.dto.request.subscription.PayosWebhookRequest.PayosWebhookData;
import com.jp.elearningjp.dto.response.subscription.PaymentOrderResponse;
import com.jp.elearningjp.dto.response.subscription.UserSubscriptionResponse;
import com.jp.elearningjp.dto.response.subscription.UserTokenWalletResponse;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.service.curriculum.EnrollmentService;
import com.jp.elearningjp.service.curriculum.ProgressService;
import com.jp.elearningjp.service.exam.AdminExamService;
import com.jp.elearningjp.service.exam.ExamAttemptService;
import com.jp.elearningjp.service.subscription.DailyPracticeLimitService;
import com.jp.elearningjp.service.subscription.PaymentService;
import com.jp.elearningjp.service.subscription.SubscriptionService;
import com.jp.elearningjp.shared.enums.AttemptType;
import com.jp.elearningjp.shared.enums.JlptLevel;
import com.jp.elearningjp.shared.enums.SessionType;
import com.jp.elearningjp.shared.util.PayosChecksumUtil;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Scenario A11 — gói PRO (Premium): chặn nội dung premium, mua gói qua PayOS, mở khóa, hết hạn.
 *
 * <pre>
 * học viên FREE: khóa / đề premium bị chặn, giới hạn 10 từ luyện viết mỗi ngày, ví token trừ theo thứ tự
 *   → xem thử mã giảm giá → tạo đơn (PENDING) → webhook PayOS hợp lệ → đơn PAID, gói PRO có hạn, dùng mã giảm giá 1 lần
 *   → khóa / đề premium mở, không giới hạn luyện viết, không trừ token; webhook gửi lại không nhân đôi
 * webhook sai (thiếu tiền, sai chữ ký, mã đơn lạ, thanh toán thất bại) không kích hoạt gói
 * mua tiếp thì cộng dồn hạn; gói hết hạn thì mất quyền ngay; gói trọn đời không có hạn
 * </pre>
 *
 * Webhook được ký bằng khóa checksum giả của {@link ScenarioTestBase}; không gọi PayOS thật. Cần Docker.
 */
class PremiumSubscriptionScenarioTest extends ScenarioTestBase {

    private static final String CHECKSUM_KEY = ScenarioTestBase.PAYOS_CHECKSUM_KEY;

    @Autowired SubscriptionService subscriptionService;
    @Autowired PaymentService paymentService;
    @Autowired DailyPracticeLimitService practiceLimitService;
    @Autowired EnrollmentService enrollmentService;
    @Autowired ProgressService progressService;
    @Autowired AdminExamService adminExamService;
    @Autowired ExamAttemptService examAttemptService;

    @Test
    @DisplayName("FREE bị chặn nội dung premium và giới hạn luyện viết → mua PRO có mã giảm giá → webhook hợp lệ mở khóa tất cả; webhook gửi lại không nhân đôi")
    void freeStudentBuysProAndUnlocksPremium() {
        long adminId = createAdmin("admin-premium");
        long studentId = createStudent("mua-pro");
        PremiumContent premium = premiumContent(adminId);
        String couponCode = newCoupon("PERCENTAGE", 10);

        // 1. FREE: không phải PRO, ví 3000 token dùng thử + 500/ngày, trừ token ưu tiên phần miễn phí hằng ngày trước
        assertThat(subscriptionService.isUserPro(studentId)).isFalse();
        UserSubscriptionResponse free = subscriptionService.getMySubscription(studentId);
        assertThat(free.getPlanId()).isEqualTo("FREE");
        assertThat(free.getIsPro()).isFalse();
        UserTokenWalletResponse wallet = subscriptionService.getMyWallet(studentId);
        assertThat(wallet.getTotalAvailableTokens()).isEqualTo(3500);
        subscriptionService.deductTokens(studentId, 700);
        wallet = subscriptionService.getMyWallet(studentId);
        assertThat(wallet.getDailyFreeBalance()).isZero();
        assertThat(wallet.getTrialBalance()).isEqualTo(2800);

        // 2. FREE: khóa premium và đề premium bị chặn; luyện viết tối đa 10 từ / ngày
        loginAs(studentId);
        assertErrorCode(() -> enrollmentService.enrollInCourse(premium.courseId()), ErrorCode.PREMIUM_REQUIRED);
        assertErrorCode(() -> examAttemptService.startExam(premium.examId(), studentId, fullExam()), ErrorCode.PREMIUM_REQUIRED);
        practiceLimitService.checkLimit(studentId, 10);
        assertErrorCode(() -> practiceLimitService.checkLimit(studentId, 11), ErrorCode.PREMIUM_REQUIRED);
        practiceLimitService.recordUsage(studentId, 10);
        assertThat(practiceLimitService.getRemainingWordsToday(studentId)).isZero();
        assertErrorCode(() -> practiceLimitService.checkLimit(studentId, 1), ErrorCode.PREMIUM_REQUIRED);

        // 3. Xem thử mã giảm giá (mã lạ không hợp lệ), tạo đơn: giá gốc 99.000đ, giảm 10%
        assertThat(paymentService.applyCoupon(ApplyCouponRequest.builder().planId("PRO_1M").code(couponCode).build())
                .getFinalAmountVnd()).isEqualTo(89_100);
        assertThat(paymentService.applyCoupon(ApplyCouponRequest.builder().planId("PRO_1M").code("KHONG-CO").build())
                .getIsValid()).isFalse();
        PaymentOrderResponse order = paymentService.createPaymentOrder(studentId,
                CreatePaymentOrderRequest.builder().planId("PRO_1M").couponCode(couponCode).build());
        assertThat(order.getStatus()).isEqualTo("PENDING");
        assertThat(order.getOriginalAmountVnd()).isEqualTo(99_000);
        assertThat(order.getDiscountAmountVnd()).isEqualTo(9_900);
        assertThat(order.getAmountVnd()).isEqualTo(89_100);
        assertThat(subscriptionService.isUserPro(studentId)).isFalse();      // chưa thanh toán thì chưa là PRO
        assertThat(couponUsedCount(couponCode)).isZero();

        // 4. PayOS báo thanh toán thành công → đơn PAID, gói PRO 30 ngày, dùng mã giảm giá 1 lần
        assertThat(webhook(paidWebhook(order.getOrderCode(), order.getAmountVnd()))).isTrue();
        assertThat(orderStatus(order.getOrderCode())).isEqualTo("PAID");
        assertThat(subscriptionService.isUserPro(studentId)).isTrue();
        UserSubscriptionResponse pro = subscriptionService.getMySubscription(studentId);
        assertThat(pro.getPlanId()).isEqualTo("PRO_1M");
        assertThat(Duration.between(Instant.now(), pro.getEndAt())).isBetween(Duration.ofDays(29), Duration.ofDays(30).plusMinutes(5));
        assertThat(couponUsedCount(couponCode)).isEqualTo(1);

        // 5. PRO: khóa / đề premium mở, luyện viết không giới hạn, không bị trừ token
        enrollmentService.enrollInCourse(premium.courseId());
        assertThat(examAttemptService.startExam(premium.examId(), studentId, fullExam()).getAttemptId()).isNotNull();
        practiceLimitService.checkLimit(studentId, 500);
        int tokensBefore = subscriptionService.getMyWallet(studentId).getTotalAvailableTokens();
        subscriptionService.deductTokens(studentId, 1000);
        assertThat(subscriptionService.getMyWallet(studentId).getTotalAvailableTokens()).isEqualTo(tokensBefore);

        // 6. PayOS gửi lại cùng webhook: vẫn báo xử lý xong nhưng không nhân đôi gói, không dùng thêm mã giảm giá
        assertThat(webhook(paidWebhook(order.getOrderCode(), order.getAmountVnd()))).isTrue();
        assertThat(proSubscriptionRows(studentId, "PRO_1M")).isEqualTo(1);
        assertThat(couponUsedCount(couponCode)).isEqualTo(1);
    }

    @Test
    @DisplayName("PayOS gửi trùng 2 webhook cùng lúc: chỉ kích hoạt gói 1 lần, cả 2 đều báo xử lý xong")
    void concurrentDuplicateWebhooksActivateOnce() throws Exception {
        long studentId = createStudent("webhook-trung");
        PaymentOrderResponse order = paymentService.createPaymentOrder(studentId,
                CreatePaymentOrderRequest.builder().planId("PRO_1M").build());

        // 2 luồng chờ cùng 1 hiệu lệnh rồi gọi webhook — tái hiện PayOS retry khi request đầu chưa trả lời
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Boolean> call = () -> {
                go.await();
                return webhook(paidWebhook(order.getOrderCode(), order.getAmountVnd()));
            };
            var first = pool.submit(call);
            var second = pool.submit(call);
            go.countDown();
            assertThat(first.get()).isTrue();
            assertThat(second.get()).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(orderStatus(order.getOrderCode())).isEqualTo("PAID");
        assertThat(proSubscriptionRows(studentId, "PRO_1M")).isEqualTo(1);
    }

    @Test
    @DisplayName("Webhook sai không kích hoạt gói: thiếu tiền, sai chữ ký, mã đơn lạ, thanh toán thất bại")
    void invalidWebhooksNeverActivateProSubscription() {
        long studentId = createStudent("webhook-sai");
        PaymentOrderResponse order = paymentService.createPaymentOrder(studentId,
                CreatePaymentOrderRequest.builder().planId("PRO_1M").build());
        long code = order.getOrderCode();
        int price = order.getAmountVnd();

        assertThat(webhook(paidWebhook(code, price - 1))).isFalse();            // thiếu tiền
        assertThat(webhook(withSignature(paidWebhook(code, price), "chu-ky-sai"))).isFalse();
        assertThat(webhook(paidWebhook(code + 7, price))).isFalse();             // đơn không tồn tại
        PayosWebhookRequest failed = paidWebhook(code, price);
        failed.setCode("01");
        failed.setSuccess(false);
        assertThat(webhook(sign(failed))).isFalse();                              // PayOS báo thất bại

        assertThat(orderStatus(code)).isEqualTo("PENDING");
        assertThat(subscriptionService.isUserPro(studentId)).isFalse();
    }

    /**
     * Endpoint {@code /subscriptions/webhook} public: trước đây webhook KHÔNG kèm signature vẫn kích hoạt PRO
     * (chỉ cần biết {@code orderCode}). Nay chữ ký là bắt buộc.
     */
    @Test
    @DisplayName("Webhook KHÔNG kèm chữ ký phải bị từ chối khi đã cấu hình checksum key")
    void unsignedWebhookIsRejectedWhenChecksumKeyIsConfigured() {
        long studentId = createStudent("webhook-khong-ky");
        PaymentOrderResponse order = paymentService.createPaymentOrder(studentId,
                CreatePaymentOrderRequest.builder().planId("PRO_1M").build());

        PayosWebhookRequest unsigned = paidWebhook(order.getOrderCode(), order.getAmountVnd());
        unsigned.setSignature(null);

        assertThat(webhook(unsigned)).isFalse();
        assertThat(subscriptionService.isUserPro(studentId)).isFalse();
    }

    @Test
    @DisplayName("Mua tiếp thì cộng dồn hạn; gói hết hạn thì mất quyền premium ngay; gói trọn đời không có hạn")
    void renewalStacksExpiryRevokesAndLifetimeNeverExpires() {
        long studentId = createStudent("gia-han");
        CourseFixture course = createPublishedCourse(1);
        jdbc.update("UPDATE courses SET is_premium = TRUE WHERE id = ?", course.courseId());
        long lessonId = course.lessonIds().get(0);

        // 1. Mua 1 tháng, rồi mua tiếp 1 tháng khi còn hạn → hạn mới = hạn cũ + 30 ngày
        buy(studentId, "PRO_1M");
        Instant firstEnd = subscriptionService.getMySubscription(studentId).getEndAt();
        buy(studentId, "PRO_1M");
        assertThat(proSubscriptionRows(studentId, "PRO_1M")).isEqualTo(2);
        assertThat(latestSubscriptionEnd(studentId)).isAfterOrEqualTo(firstEnd.plus(Duration.ofDays(30)).minusSeconds(5));

        // 2. Đang PRO: đăng ký và học khóa premium được
        loginAs(studentId);
        enrollmentService.enrollInCourse(course.courseId());
        assertThat(progressService.startLesson(lessonId).getStatus()).isNotNull();

        // 3. Mọi gói hết hạn → mất quyền ngay (kể cả khóa đã đăng ký), thông tin gói về FREE
        jdbc.update("UPDATE user_subscriptions SET end_at = now() - interval '1 day' WHERE user_id = ? AND plan_id <> 'FREE'", studentId);
        assertThat(subscriptionService.isUserPro(studentId)).isFalse();
        assertThat(subscriptionService.getMySubscription(studentId).getPlanId()).isEqualTo("FREE");
        assertErrorCode(() -> progressService.startLesson(lessonId), ErrorCode.PREMIUM_REQUIRED);

        // 4. Mua trọn đời: không có hạn, quyền được khôi phục
        buy(studentId, "PRO_LIFETIME");
        UserSubscriptionResponse lifetime = subscriptionService.getMySubscription(studentId);
        assertThat(lifetime.getPlanId()).isEqualTo("PRO_LIFETIME");
        assertThat(lifetime.getEndAt()).isNull();
        assertThat(progressService.startLesson(lessonId).getStatus()).isNotNull();
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    private record PremiumContent(long courseId, long examId) {
    }

    /** 1 khóa premium đã xuất bản (1 bài) và 1 đề thi premium đã xuất bản (1 câu). */
    private PremiumContent premiumContent(long adminId) {
        CourseFixture course = createPublishedCourse(1);
        jdbc.update("UPDATE courses SET is_premium = TRUE WHERE id = ?", course.courseId());

        loginAsAdmin(adminId);
        long examId = adminExamService.importExam(ImportExamRequest.builder()
                .title("Đề premium " + UUID.randomUUID())
                .jlptLevel(JlptLevel.N5)
                .sections(List.of(ImportSectionRequest.builder()
                        .sessionType(SessionType.VOCABULARY).sectionTitle("Từ vựng")
                        .questions(List.of(ImportQuestionRequest.builder().questionText("Câu 1").options(List.of(
                                ImportOptionRequest.builder().optionKey((short) 1).optionText("A").isCorrect(true).build(),
                                ImportOptionRequest.builder().optionKey((short) 2).optionText("B").isCorrect(false).build())).build()))
                        .build()))
                .build(), adminId);
        adminExamService.setExamPremium(examId, true);
        adminExamService.publishExam(examId);
        return new PremiumContent(course.courseId(), examId);
    }

    private static StartExamRequest fullExam() {
        return StartExamRequest.builder().attemptType(AttemptType.FULL_EXAM).build();
    }

    private String newCoupon(String type, int value) {
        String code = "SCN" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        jdbc.update("INSERT INTO coupons (code, discount_type, discount_value, is_active) VALUES (?, ?, ?, TRUE)", code, type, value);
        return code;
    }

    /** Gửi webhook dạng JSON như PayOS gửi tới controller. */
    private boolean webhook(PayosWebhookRequest request) {
        return paymentService.handlePayosWebhook(new ObjectMapper().valueToTree(request));
    }

    /** Tạo đơn và giả lập PayOS báo thanh toán đủ tiền. */
    private void buy(long userId, String planId) {
        PaymentOrderResponse order = paymentService.createPaymentOrder(userId,
                CreatePaymentOrderRequest.builder().planId(planId).build());
        assertThat(webhook(paidWebhook(order.getOrderCode(), order.getAmountVnd()))).isTrue();
    }

    /** Webhook thanh toán thành công, ký đúng bằng khóa checksum như PayOS. */
    private PayosWebhookRequest paidWebhook(long orderCode, int amount) {
        PayosWebhookRequest request = PayosWebhookRequest.builder()
                .code("00").desc("success").success(true)
                .data(PayosWebhookData.builder()
                        .orderCode(orderCode).amount(amount).description("EJP " + orderCode)
                        .accountNumber("0000000000").reference("REF" + orderCode)
                        .transactionDateTime("2026-12-01 10:00:00").currency("VND")
                        .paymentLinkId("link-" + orderCode).build())
                .build();
        return sign(request);
    }

    /** Ký đúng cách PayOS: các trường của data xếp theo alphabet, nối {@code key=value} bằng {@code &}, HMAC-SHA256. */
    private static PayosWebhookRequest sign(PayosWebhookRequest request) {
        PayosWebhookData d = request.getData();
        Map<String, Object> data = new TreeMap<>();
        data.put("orderCode", d.getOrderCode());
        data.put("amount", d.getAmount());
        data.put("description", d.getDescription());
        data.put("accountNumber", d.getAccountNumber());
        data.put("reference", d.getReference());
        data.put("transactionDateTime", d.getTransactionDateTime());
        data.put("currency", d.getCurrency());
        data.put("paymentLinkId", d.getPaymentLinkId());
        StringBuilder sb = new StringBuilder();
        data.forEach((k, v) -> {
            if (v != null) {
                if (sb.length() > 0) sb.append("&");
                sb.append(k).append("=").append(v);
            }
        });
        return withSignature(request, PayosChecksumUtil.hmacSha256(sb.toString(), CHECKSUM_KEY));
    }

    private static PayosWebhookRequest withSignature(PayosWebhookRequest request, String signature) {
        request.setSignature(signature);
        return request;
    }

    private static void assertErrorCode(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call)
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(expected);
    }

    // ------------------------------------------------------------------ đọc kết quả

    private String orderStatus(long orderCode) {
        return jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_code = ?", String.class, orderCode);
    }

    private int couponUsedCount(String code) {
        return jdbc.queryForObject("SELECT used_count FROM coupons WHERE code = ?", Integer.class, code);
    }

    private int proSubscriptionRows(long userId, String planId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM user_subscriptions WHERE user_id = ? AND plan_id = ?", Integer.class, userId, planId);
    }

    private Instant latestSubscriptionEnd(long userId) {
        return jdbc.queryForObject(
                "SELECT max(end_at) FROM user_subscriptions WHERE user_id = ?", java.sql.Timestamp.class, userId).toInstant();
    }
}
