package com.pointpay.guard.service;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pointpay.guard.api.dto.ApprovePaymentRequest;
import com.pointpay.guard.api.dto.CancelPaymentRequest;
import com.pointpay.guard.api.dto.CreateOrderRequest;
import com.pointpay.guard.domain.order.OrderStatus;
import com.pointpay.guard.domain.payment.PaymentStatus;
import com.pointpay.guard.domain.user.PointUser;
import com.pointpay.guard.domain.wallet.Wallet;
import com.pointpay.guard.global.exception.InvalidPaymentStateException;
import com.pointpay.guard.repository.OrderRepository;
import com.pointpay.guard.repository.PaymentRepository;
import com.pointpay.guard.repository.UserRepository;
import com.pointpay.guard.repository.WalletRepository;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 같은 결제의 취소와 정산이 겹치면 먼저 결제 행을 잠근 쪽만 반영되는지 검증한다.
 * 앞선 작업의 트랜잭션을 연 채로 뒤 작업을 시작해, 순서를 운에 맡기지 않고 고정한다.
 */
abstract class CancelSettlementRaceTestSupport {

    private static final long INITIAL_BALANCE = 100_000L;
    private static final long ORDER_AMOUNT = 10_000L;

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private PaymentTransactionService paymentTransactionService;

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
    private TransactionTemplate transactionTemplate;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private Long userId;
    private Long orderId;
    private Long paymentId;

    @BeforeEach
    void setUp() {
        PointUser user = userRepository.save(new PointUser("cancel-settlement-" + UUID.randomUUID()));
        walletRepository.save(new Wallet(user, INITIAL_BALANCE));
        userId = user.getId();
        orderId = orderService.create(new CreateOrderRequest(userId, ORDER_AMOUNT)).orderId();
        paymentId = paymentService.approve(new ApprovePaymentRequest(orderId, "key-" + UUID.randomUUID())).paymentId();
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    @Test
    void cancelWaitsForSettlementAndIsRejected() throws Exception {
        Future<?> cancel = transactionTemplate.execute(status -> {
            assertThat(paymentTransactionService.settleApprovedPayments().settledPaymentIds()).contains(paymentId);
            return startAndAssertWaiting(() -> paymentService.cancel(paymentId, new CancelPaymentRequest("경합")));
        });

        assertThatThrownBy(() -> cancel.get(10, SECONDS)).hasCauseInstanceOf(InvalidPaymentStateException.class);
        assertFinalState(PaymentStatus.SETTLED, OrderStatus.SETTLED, INITIAL_BALANCE - ORDER_AMOUNT);
    }

    @Test
    void settlementWaitsForCancelAndSkipsPayment() throws Exception {
        Future<?> settlement = transactionTemplate.execute(status -> {
            paymentTransactionService.cancel(paymentId, new CancelPaymentRequest("경합"));
            return startAndAssertWaiting(() -> {
                assertThat(paymentService.settleApprovedPayments().settledPaymentIds()).doesNotContain(paymentId);
                return null;
            });
        });

        settlement.get(10, SECONDS);
        assertFinalState(PaymentStatus.CANCELED, OrderStatus.CANCELED, INITIAL_BALANCE);
    }

    private Future<?> startAndAssertWaiting(Callable<?> action) {
        Future<?> future = executor.submit(action);
        assertThatThrownBy(() -> future.get(300, MILLISECONDS)).isInstanceOf(TimeoutException.class);
        return future;
    }

    private void assertFinalState(PaymentStatus paymentStatus, OrderStatus orderStatus, long balance) {
        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(paymentStatus);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(orderStatus);
        assertThat(walletRepository.findByUserId(userId).orElseThrow().getBalance()).isEqualTo(balance);
    }
}
