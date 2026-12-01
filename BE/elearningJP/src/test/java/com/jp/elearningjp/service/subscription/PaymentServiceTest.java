package com.jp.elearningjp.service.subscription;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jp.elearningjp.dto.request.subscription.CreatePaymentOrderRequest;
import com.jp.elearningjp.entity.subscription.PaymentOrder;
import com.jp.elearningjp.entity.subscription.SubscriptionPlan;
import com.jp.elearningjp.entity.user.User;
import com.jp.elearningjp.exception.AppException;
import com.jp.elearningjp.exception.ErrorCode;
import com.jp.elearningjp.repository.subscription.CouponRepository;
import com.jp.elearningjp.repository.subscription.PaymentOrderRepository;
import com.jp.elearningjp.repository.subscription.SubscriptionPlanRepository;
import com.jp.elearningjp.repository.user.UserRepository;
import com.jp.elearningjp.shared.util.PayosChecksumUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Webhook PayOS chỉ kích hoạt PRO khi chữ ký hợp lệ; PayOS lỗi thì không hiện QR dự phòng. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PaymentServiceTest {

    private static final String KEY = "checksum-key";
    private static final long ORDER_CODE = 123456L;
    private final ObjectMapper om = new ObjectMapper();

    @Mock PaymentOrderRepository paymentOrderRepository;
    @Mock SubscriptionPlanRepository planRepository;
    @Mock CouponRepository couponRepository;
    @Mock UserRepository userRepository;
    @Mock SubscriptionService subscriptionService;

    @InjectMocks PaymentService paymentService;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(paymentService, "payosChecksumKey", KEY);
        User user = User.builder().build();
        user.setId(6L);
        PaymentOrder order = PaymentOrder.builder()
                .orderCode(ORDER_CODE).user(user)
                .plan(SubscriptionPlan.builder().id("PRO_1M").build())
                .amountVnd(99000).status("PENDING").build();
        when(paymentOrderRepository.findByOrderCode(ORDER_CODE)).thenReturn(Optional.of(order));
        // Không có webhook nào chạy song song → request này đổi được PENDING → PAID
        when(paymentOrderRepository.markPaidIfPending(eq(ORDER_CODE), any())).thenReturn(1);
    }

    /** data giống PayOS gửi: có cả trường ngoài DTO và trường null. */
    private ObjectNode data(int amount) {
        ObjectNode d = om.createObjectNode();
        d.put("orderCode", ORDER_CODE);
        d.put("amount", amount);
        d.put("description", "EJP 123456");
        d.put("reference", "FT123");
        d.put("counterAccountName", "NGUYEN VAN A");
        d.putNull("virtualAccountNumber");
        return d;
    }

    private JsonNode webhook(ObjectNode data, String signature) {
        ObjectNode body = om.createObjectNode();
        body.put("code", "00");
        body.put("success", true);
        body.set("data", data);
        if (signature != null) body.put("signature", signature);
        return body;
    }

    /** Ký theo cách SDK PayOS: sort key, null → "". */
    private String sign(ObjectNode data) {
        StringBuilder sb = new StringBuilder();
        new TreeMap<>(om.convertValue(data, Map.class)).forEach((k, v) ->
                sb.append(sb.isEmpty() ? "" : "&").append(k).append('=').append(v == null ? "" : v));
        return PayosChecksumUtil.hmacSha256(sb.toString(), KEY);
    }

    @Test
    void webhookKhongCoChuKy_khongKichHoatPro() {
        assertThat(paymentService.handlePayosWebhook(webhook(data(99000), null))).isFalse();
        verify(subscriptionService, never()).activateProSubscription(anyLong(), anyString());
    }

    @Test
    void webhookSaiChuKy_khongKichHoatPro() {
        assertThat(paymentService.handlePayosWebhook(webhook(data(99000), "deadbeef"))).isFalse();
        verify(subscriptionService, never()).activateProSubscription(anyLong(), anyString());
    }

    @Test
    void chuaCauHinhKey_tuChoiWebhook() {
        ReflectionTestUtils.setField(paymentService, "payosChecksumKey", "");
        ObjectNode d = data(99000);
        assertThat(paymentService.handlePayosWebhook(webhook(d, sign(d)))).isFalse();
        verify(subscriptionService, never()).activateProSubscription(anyLong(), anyString());
    }

    @Test
    void webhookDungChuKy_kichHoatPro() {
        ObjectNode d = data(99000);
        assertThat(paymentService.handlePayosWebhook(webhook(d, sign(d)))).isTrue();
        verify(subscriptionService).activateProSubscription(6L, "PRO_1M");
    }

    @Test
    void webhookDungChuKyNhungThieuTien_khongKichHoatPro() {
        ObjectNode d = data(1000);
        assertThat(paymentService.handlePayosWebhook(webhook(d, sign(d)))).isFalse();
        verify(subscriptionService, never()).activateProSubscription(anyLong(), anyString());
    }

    @Test
    void daCauHinhPayosMaGoiLoi_baoLoiKhongHienQrDuPhong() {
        // client-id/api-key có nhưng gọi PayOS thất bại (key giả → 401 hoặc lỗi mạng)
        ReflectionTestUtils.setField(paymentService, "payosClientId", "fake-client");
        ReflectionTestUtils.setField(paymentService, "payosApiKey", "fake-key");
        when(userRepository.findById(6L)).thenReturn(Optional.of(User.builder().build()));
        when(planRepository.findById("PRO_1M"))
                .thenReturn(Optional.of(SubscriptionPlan.builder().id("PRO_1M").priceVnd(99000).build()));
        CreatePaymentOrderRequest req = new CreatePaymentOrderRequest();
        req.setPlanId("PRO_1M");

        assertThatThrownBy(() -> paymentService.createPaymentOrder(6L, req))
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(ErrorCode.PAYMENT_GATEWAY_ERROR);
        verify(paymentOrderRepository, never()).save(any());
    }
}
