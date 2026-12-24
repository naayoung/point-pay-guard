package com.pointpay.guard.service;

import com.pointpay.guard.api.dto.ApprovePaymentRequest;
import com.pointpay.guard.api.dto.CancelPaymentRequest;
import com.pointpay.guard.api.dto.PaymentResponse;
import com.pointpay.guard.api.dto.SettlementResponse;
import com.pointpay.guard.global.exception.DuplicatePaymentRequestException;
import com.pointpay.guard.global.exception.ErrorCode;
import com.pointpay.guard.global.exception.ResourceNotFoundException;
import com.pointpay.guard.service.redis.IdempotencyGuard;
import com.pointpay.guard.service.redis.PaymentLockManager;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentTransactionService paymentTransactionService;
    private final PaymentQueryService paymentQueryService;
    private final IdempotencyGuard idempotencyGuard;
    private final PaymentLockManager paymentLockManager;

    public PaymentService(
            PaymentTransactionService paymentTransactionService,
            PaymentQueryService paymentQueryService,
            IdempotencyGuard idempotencyGuard,
            PaymentLockManager paymentLockManager
    ) {
        this.paymentTransactionService = paymentTransactionService;
        this.paymentQueryService = paymentQueryService;
        this.idempotencyGuard = idempotencyGuard;
        this.paymentLockManager = paymentLockManager;
    }

    public PaymentResponse approve(ApprovePaymentRequest request) {
        // Redis 멱등성 키를 먼저 선점해서 같은 결제 요청이 동시에 들어오는 것을 입구에서 막는다.
        Optional<String> claimed = idempotencyGuard.claim(request.idempotencyKey());
        if (claimed.isEmpty()) {
            return existingResultOrInProgress(request);
        }
        String token = claimed.get();

        PaymentResponse response;
        try {
            // 같은 주문에 대한 승인 처리는 하나만 통과시키고, 실제 정합성은 DB 트랜잭션에서 보장한다.
            response = paymentLockManager.execute(
                    "order:" + request.orderId(),
                    () -> paymentTransactionService.approve(request)
            );
        } catch (DataIntegrityViolationException e) {
            // 키가 먼저 만료되면 다른 주문의 요청이 같은 키를 저장하려다 unique 제약에 걸릴 수 있다.
            releaseKey(request, token);
            return existingResult(request).orElseThrow(() -> e);
        } catch (RuntimeException e) {
            // 처리 실패 시 같은 멱등성 키로 재시도할 수 있도록 Redis 선점 키를 해제한다.
            releaseKey(request, token);
            throw e;
        }

        completeKey(request.idempotencyKey(), token, response.paymentId());
        return response;
    }

    public PaymentResponse cancel(Long paymentId, CancelPaymentRequest request) {
        return paymentLockManager.execute(
                "payment:" + paymentId,
                () -> paymentTransactionService.cancel(paymentId, request)
        );
    }

    public SettlementResponse settleApprovedPayments() {
        return paymentLockManager.execute(
                "settlement:run",
                paymentTransactionService::settleApprovedPayments
        );
    }

    private void releaseKey(ApprovePaymentRequest request, String token) {
        try {
            idempotencyGuard.release(request.idempotencyKey(), token);
        } catch (RuntimeException e) {
            // 해제 실패가 원래 예외를 덮지 않게 한다. 키가 남으면 처리 중 키가 만료될 때까지(기본 30초) 같은 키의 재요청은 409로 거절된다.
            log.error("결제 처리 실패 후 멱등성 키 해제에 실패했습니다. orderId={}", request.orderId(), e);
        }
    }

    private void completeKey(String idempotencyKey, String token, Long paymentId) {
        try {
            idempotencyGuard.complete(idempotencyKey, token, paymentId);
        } catch (RuntimeException e) {
            // 결제는 이미 커밋됐으므로 기록 실패를 고객에게 오류로 돌려주지 않는다.
            // 키는 만료될 때까지 처리 중으로 남을 수 있지만, 같은 키의 재요청은 DB에서 기존 결제를 찾아 돌려준다.
            log.error("결제 커밋 후 멱등성 키 완료 기록에 실패했습니다. paymentId={}", paymentId, e);
        }
    }

    private PaymentResponse existingResultOrInProgress(ApprovePaymentRequest request) {
        return existingResult(request).orElseThrow(() -> new DuplicatePaymentRequestException(
                ErrorCode.DUPLICATE_PAYMENT_REQUEST,
                "동일한 멱등성 키의 결제 요청이 처리 중입니다. idempotencyKey=" + request.idempotencyKey()
        ));
    }

    private Optional<PaymentResponse> existingResult(ApprovePaymentRequest request) {
        try {
            // 같은 주문의 재요청이면 새로 결제하지 않고 기존 결제 결과를 돌려준다.
            return Optional.of(paymentQueryService.getPaymentByIdempotencyKey(request.idempotencyKey())
                    .requireSameOrder(request.orderId()));
        } catch (ResourceNotFoundException e) {
            return Optional.empty();
        }
    }
}
