package com.jp.elearningjp.repository.subscription;

import com.jp.elearningjp.entity.subscription.PaymentOrder;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface PaymentOrderRepository extends JpaRepository<PaymentOrder, UUID> {
    Optional<PaymentOrder> findByOrderCode(Long orderCode);

    /**
     * PENDING → PAID trong 1 câu UPDATE: 2 webhook trùng chạy song song thì chỉ 1 cái đổi được (trả 1), cái còn lại trả 0.
     * Không clear persistence context: caller còn đọc coupon/user lazy của entity đã load.
     */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE PaymentOrder o SET o.status = 'PAID', o.paidAt = :paidAt WHERE o.orderCode = :orderCode AND o.status = 'PENDING'")
    int markPaidIfPending(@Param("orderCode") Long orderCode, @Param("paidAt") Instant paidAt);
}

