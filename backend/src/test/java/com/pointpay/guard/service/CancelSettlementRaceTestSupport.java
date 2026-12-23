package com.pointpay.guard.service;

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
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 같은 결제의 취소와 정산이 겹치면 먼저 결제 행을 잠근 쪽만 반영되는지 검증한다.
 * 앞선 작업의 트랜잭션을 연 채로 뒤 작업을 시작하고, 뒤 작업이 결제 행의 잠금을 기다리는 것을
 * DB에서 확인한 다음에만 앞선 트랜잭션을 끝낸다.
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

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private Long userId;
    private Long orderId;
    private Long paymentId;

    /** 현재 연결의 DB 세션 ID를 돌려주는 SQL. */
    protected abstract String currentSessionSql();

    /** 지정한 세션 때문에 잠금을 기다리는 다른 세션이 실행 중인 SQL을 찾는 SQL. */
    protected abstract String blockedStatementsSql();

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
            return startAndAwaitPaymentLock(() -> paymentService.cancel(paymentId, new CancelPaymentRequest("경합")));
        });

        assertThatThrownBy(() -> cancel.get(10, SECONDS)).hasCauseInstanceOf(InvalidPaymentStateException.class);
        assertFinalState(PaymentStatus.SETTLED, OrderStatus.SETTLED, INITIAL_BALANCE - ORDER_AMOUNT);
    }

    @Test
    void settlementWaitsForCancelAndSkipsPayment() throws Exception {
        Future<?> settlement = transactionTemplate.execute(status -> {
            paymentTransactionService.cancel(paymentId, new CancelPaymentRequest("경합"));
            return startAndAwaitPaymentLock(() -> {
                assertThat(paymentService.settleApprovedPayments().settledPaymentIds()).doesNotContain(paymentId);
                return null;
            });
        });

        settlement.get(10, SECONDS);
        assertFinalState(PaymentStatus.CANCELED, OrderStatus.CANCELED, INITIAL_BALANCE);
    }

    /** 앞선 트랜잭션 안에서 호출한다. 뒤 작업이 이 트랜잭션에 막혀야만 정상으로 끝난다. */
    private Future<?> startAndAwaitPaymentLock(Callable<?> action) {
        Object blockerSession = jdbcTemplate.queryForObject(currentSessionSql(), Object.class);
        Future<?> future = executor.submit(action);
        assertThat(awaitBlockedStatement(blockerSession, future))
                .as("뒤 작업은 결제를 잠그며 읽는 조회에서 기다려야 한다")
                .startsWithIgnoringCase("select")
                .containsIgnoringCase("payments")
                .containsPattern("(?i)for (no key )?update");
        return future;
    }

    private String awaitBlockedStatement(Object blockerSession, Future<?> future) {
        // 트랜잭션 안에서는 세션 정보가 처음 읽은 값으로 고정될 수 있어 별도 연결로 확인한다.
        try (Connection connection = dataSource.getConnection()) {
            JdbcTemplate monitor = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
            while (Instant.now().isBefore(deadline)) {
                List<String> blocked = monitor.queryForList(blockedStatementsSql(), String.class, blockerSession);
                if (!blocked.isEmpty()) {
                    return blocked.get(0);
                }
                assertThat(future.isDone()).as("뒤 작업이 잠금을 기다리지 않고 끝남").isFalse();
                Thread.sleep(20L);
            }
            throw new AssertionError("뒤 작업이 10초 안에 잠금 대기에 들어가지 않음");
        } catch (SQLException exception) {
            throw new IllegalStateException(exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private void assertFinalState(PaymentStatus paymentStatus, OrderStatus orderStatus, long balance) {
        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(paymentStatus);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(orderStatus);
        assertThat(walletRepository.findByUserId(userId).orElseThrow().getBalance()).isEqualTo(balance);
    }
}
