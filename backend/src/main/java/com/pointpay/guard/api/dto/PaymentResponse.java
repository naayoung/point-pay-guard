package com.pointpay.guard.api.dto;

import com.pointpay.guard.domain.payment.Payment;
import com.pointpay.guard.domain.payment.PaymentStatus;
import com.pointpay.guard.global.exception.ErrorCode;
import com.pointpay.guard.global.exception.IdempotencyKeyMismatchException;
import java.time.Instant;

public record PaymentResponse(
        Long paymentId,
        Long orderId,
        Long userId,
        Long amount,
        PaymentStatus status,
        String idempotencyKey,
        Instant approvedAt,
        Instant canceledAt,
        Instant settledAt
) {
    public static PaymentResponse from(Payment payment) {
        return new PaymentResponse(
                payment.getId(),
                payment.getOrder().getId(),
                payment.getUser().getId(),
                payment.getAmount(),
                payment.getStatus(),
                payment.getIdempotencyKey(),
                payment.getApprovedAt(),
                payment.getCanceledAt(),
                payment.getSettledAt()
        );
    }

    /**
     * 멱등성 키로 찾은 기존 결제가 요청한 주문의 것인지 확인한다.
     * 다른 주문이면 기존 주문 정보를 노출하지 않고 거절한다.
     */
    public PaymentResponse requireSameOrder(Long requestedOrderId) {
        // Long 객체이므로 ==가 아닌 equals로 값을 비교한다.
        if (!orderId.equals(requestedOrderId)) {
            throw new IdempotencyKeyMismatchException(
                    ErrorCode.IDEMPOTENCY_KEY_MISMATCH,
                    "이미 다른 주문에 사용된 멱등성 키입니다. idempotencyKey=" + idempotencyKey
            );
        }
        return this;
    }
}
