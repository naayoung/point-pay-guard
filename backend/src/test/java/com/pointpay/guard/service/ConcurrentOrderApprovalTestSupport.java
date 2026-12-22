package com.pointpay.guard.service;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.pointpay.guard.api.dto.ApprovePaymentRequest;
import com.pointpay.guard.api.dto.CreateOrderRequest;
import com.pointpay.guard.api.dto.PaymentResponse;
import com.pointpay.guard.domain.order.OrderStatus;
import com.pointpay.guard.domain.payment.PaymentStatus;
import com.pointpay.guard.domain.user.PointUser;
import com.pointpay.guard.domain.wallet.Wallet;
import com.pointpay.guard.repository.OrderRepository;
import com.pointpay.guard.repository.PaymentEventRepository;
import com.pointpay.guard.repository.PaymentRepository;
import com.pointpay.guard.repository.UserRepository;
import com.pointpay.guard.repository.WalletRepository;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;

/**
 * 잔액 100,000P 지갑에서 60,000P 주문 두 건을 서로 다른 키로 동시에 승인하는 시나리오.
 * 실행 환경(DB, 멱등성/락 구현)은 하위 클래스가 정한다.
 *
 * <p>테스트 메서드에 @Transactional을 붙이지 않는다. 준비 데이터가 먼저 커밋되어야
 * 두 작업 스레드의 독립 트랜잭션에서 보이고, 종료 후 조회도 커밋된 값을 새로 읽기 때문이다.
 */
@Import(ConcurrentOrderApprovalTestSupport.TransactionStartConfiguration.class)
abstract class ConcurrentOrderApprovalTestSupport {

    private static final int REPETITIONS = 100;
    private static final long INITIAL_BALANCE = 100_000L;
    private static final long ORDER_AMOUNT = 60_000L;

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private OrderService orderService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WalletRepository walletRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private PaymentEventRepository paymentEventRepository;

    @Autowired
    private TransactionStartGate transactionStartGate;

    @RepeatedTest(REPETITIONS)
    void onlyOneOfTwoConcurrentOrdersIsApproved() throws Exception {
        // 반복마다 새 사용자와 지갑을 커밋해 이전 회차의 잔액이나 결제가 섞이지 않게 한다.
        String runId = UUID.randomUUID().toString();
        PointUser user = userRepository.save(new PointUser("concurrent-" + runId));
        walletRepository.save(new Wallet(user, INITIAL_BALANCE));
        ApprovePaymentRequest first = createOrder(user, "first-" + runId);
        ApprovePaymentRequest second = createOrder(user, "second-" + runId);

        CyclicBarrier bothTransactionsStarted = transactionStartGate.reset();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<PaymentResponse> firstResponse =
                    executor.submit(() -> approve(first, bothTransactionsStarted));
            Future<PaymentResponse> secondResponse =
                    executor.submit(() -> approve(second, bothTransactionsStarted));

            // 어느 주문이 먼저 성공할지는 정하지 않고, 응답 상태의 조합만 확인한다.
            assertThat(List.of(firstResponse.get(20, SECONDS), secondResponse.get(20, SECONDS)))
                    .extracting(PaymentResponse::status)
                    .containsExactlyInAnyOrder(PaymentStatus.APPROVED, PaymentStatus.FAILED);
        } finally {
            executor.shutdownNow();
        }

        // 두 승인 트랜잭션이 모두 열린 뒤에 처리가 시작됐는지 확인한다. 순차 실행이면 2가 되지 않는다.
        assertThat(transactionStartGate.passedCount()).isEqualTo(2);

        // 응답이 아니라 커밋된 결과를 새로 읽어 최종 판정한다.
        assertThat(walletRepository.findByUserId(user.getId()).orElseThrow().getBalance())
                .isEqualTo(INITIAL_BALANCE - ORDER_AMOUNT);
        assertThat(List.of(savedOutcome(first), savedOutcome(second)))
                .containsExactlyInAnyOrder(
                        new Outcome(OrderStatus.PAID, PaymentStatus.APPROVED, List.of(
                                PaymentStatus.READY, PaymentStatus.APPROVING, PaymentStatus.APPROVED)),
                        new Outcome(OrderStatus.PAYMENT_FAILED, PaymentStatus.FAILED, List.of(
                                PaymentStatus.READY, PaymentStatus.APPROVING, PaymentStatus.FAILED))
                );
    }

    private ApprovePaymentRequest createOrder(PointUser user, String idempotencyKey) {
        Long orderId = orderService.create(new CreateOrderRequest(user.getId(), ORDER_AMOUNT)).orderId();
        return new ApprovePaymentRequest(orderId, idempotencyKey);
    }

    private PaymentResponse approve(ApprovePaymentRequest request, CyclicBarrier bothTransactionsStarted) {
        transactionStartGate.holdNextTransaction(bothTransactionsStarted);
        return paymentService.approve(request);
    }

    private Outcome savedOutcome(ApprovePaymentRequest request) {
        var order = orderRepository.findById(request.orderId()).orElseThrow();
        var payment = paymentRepository.findByIdempotencyKey(request.idempotencyKey()).orElseThrow();
        List<PaymentStatus> history = paymentEventRepository.findByPaymentIdOrderByIdAsc(payment.getId()).stream()
                .map(event -> event.getAfterStatus())
                .toList();
        return new Outcome(order.getStatus(), payment.getStatus(), history);
    }

    private record Outcome(OrderStatus orderStatus, PaymentStatus paymentStatus, List<PaymentStatus> history) {
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TransactionStartConfiguration {

        // Spring Boot가 TransactionExecutionListener Bean을 트랜잭션 매니저에 등록한다.
        @Bean
        TransactionStartGate transactionStartGate() {
            return new TransactionStartGate();
        }
    }

    /**
     * 작업 스레드의 트랜잭션이 시작된 직후 멈춰, 두 트랜잭션이 모두 열린 뒤에 함께 진행하게 한다.
     */
    static class TransactionStartGate implements TransactionExecutionListener {

        private final ThreadLocal<CyclicBarrier> pendingBarrier = new ThreadLocal<>();
        private final AtomicInteger passed = new AtomicInteger();

        CyclicBarrier reset() {
            passed.set(0);
            return new CyclicBarrier(2);
        }

        void holdNextTransaction(CyclicBarrier barrier) {
            pendingBarrier.set(barrier);
        }

        int passedCount() {
            return passed.get();
        }

        @Override
        public void afterBegin(TransactionExecution transaction, Throwable beginFailure) {
            CyclicBarrier barrier = pendingBarrier.get();
            if (barrier == null || beginFailure != null) {
                return;
            }
            pendingBarrier.remove();
            try {
                barrier.await(10, SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException("두 트랜잭션의 시작 시점을 맞추지 못했습니다.", e);
            }
            passed.incrementAndGet();
        }
    }
}
