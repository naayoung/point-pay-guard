package com.pointpay.guard.service;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.pointpay.guard.api.dto.ApprovePaymentRequest;
import com.pointpay.guard.api.dto.CreateOrderRequest;
import com.pointpay.guard.api.dto.PaymentResponse;
import com.pointpay.guard.domain.user.PointUser;
import com.pointpay.guard.domain.wallet.Wallet;
import com.pointpay.guard.repository.PaymentRepository;
import com.pointpay.guard.repository.UserRepository;
import com.pointpay.guard.repository.WalletRepository;
import java.util.UUID;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 첫 요청이 결제를 저장하고 커밋하기 전에 멱등성 키가 만료되어, 같은 키의 요청이 DB까지 들어온 상황을 검증한다.
 * 첫 요청은 키를 선점하지 않고 트랜잭션만 실행해 키가 이미 사라진 상태를 만든다.
 */
abstract class SameKeyRetryRaceTestSupport extends LockWaitTestSupport {

    protected static final long INITIAL_BALANCE = 100_000L;
    private static final long ORDER_AMOUNT = 10_000L;

    @Autowired
    protected PaymentService paymentService;

    @Autowired
    protected PaymentTransactionService paymentTransactionService;

    @Autowired
    private OrderService orderService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WalletRepository walletRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    protected TransactionTemplate transactionTemplate;

    protected final String key = "key-" + UUID.randomUUID();
    protected PaymentResponse first;
    private Long userId;
    protected Long orderId;

    @BeforeEach
    void setUp() {
        userId = newUser();
        orderId = newOrder(userId);
    }

    @Test
    void retryWaitingForUncommittedPaymentReturnsIt() throws Exception {
        Future<PaymentResponse> retry = transactionTemplate.execute(status -> {
            first = paymentTransactionService.approve(new ApprovePaymentRequest(orderId, key));
            return startAndAwaitBlocked(
                    () -> paymentService.approve(new ApprovePaymentRequest(orderId, key)),
                    statement -> assertThat(statement)
                            .as("재요청은 주문을 잠그며 읽는 조회에서 기다려야 한다")
                            .startsWithIgnoringCase("select")
                            .containsIgnoringCase("orders")
                            .containsPattern("(?i)for (no key )?update")
            );
        });

        assertThat(retry.get(10, SECONDS).paymentId()).isEqualTo(first.paymentId());
        assertPaidOnce();
    }

    protected void assertPaidOnce() {
        assertThat(paymentRepository.findAll())
                .filteredOn(payment -> payment.getOrder().getId().equals(orderId))
                .singleElement()
                .satisfies(payment -> assertThat(payment.getId()).isEqualTo(first.paymentId()));
        assertThat(balanceOf(userId)).isEqualTo(INITIAL_BALANCE - ORDER_AMOUNT);
    }

    protected long balanceOf(Long id) {
        return walletRepository.findByUserId(id).orElseThrow().getBalance();
    }

    protected Long newUser() {
        PointUser user = userRepository.save(new PointUser("same-key-retry-" + UUID.randomUUID()));
        walletRepository.save(new Wallet(user, INITIAL_BALANCE));
        return user.getId();
    }

    protected Long newOrder(Long ownerId) {
        return orderService.create(new CreateOrderRequest(ownerId, ORDER_AMOUNT)).orderId();
    }
}
