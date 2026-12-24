package com.pointpay.guard.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.pointpay.guard.api.dto.ApprovePaymentRequest;
import com.pointpay.guard.api.dto.CreateOrderRequest;
import com.pointpay.guard.api.dto.PaymentResponse;
import com.pointpay.guard.domain.order.OrderStatus;
import com.pointpay.guard.domain.payment.PaymentStatus;
import com.pointpay.guard.infrastructure.memory.InMemoryIdempotencyKeys;
import com.pointpay.guard.repository.OrderRepository;
import com.pointpay.guard.repository.PaymentEventRepository;
import com.pointpay.guard.repository.PaymentRepository;
import com.pointpay.guard.repository.WalletRepository;
import com.pointpay.guard.service.OrderService;
import com.pointpay.guard.service.PaymentService;
import com.pointpay.guard.service.redis.IdempotencyGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * 이미 결제에 사용된 Idempotency Key로 다른 주문을 요청했을 때,
 * 키가 살아 있는 경로와 만료 후 다시 선점한 경로 모두 422로 거절하는지 검증한다.
 */
@SpringBootTest(properties = "spring.datasource.url="
        + "jdbc:h2:mem:idempotency-mismatch;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE")
@AutoConfigureMockMvc
@ActiveProfiles("demo")
class PaymentIdempotencyKeyMismatchIntegrationTest {

    private static final Long DEMO_USER_ID = 1L;
    private static final String KEY = "order-a-key";

    // Long 캐시 범위(-128~127)를 벗어난 ID를 써야 == 비교 실수가 테스트에서 드러난다.
    private static final long FIRST_ORDER_ID = 1_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private OrderService orderService;

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private IdempotencyGuard idempotencyGuard;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private PaymentEventRepository paymentEventRepository;

    @Autowired
    private WalletRepository walletRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long orderA;
    private Long orderB;

    @BeforeEach
    void setUp() {
        // 요청마다 실제로 커밋되는 흐름을 검증하므로 롤백 대신 직접 초기화한다.
        paymentEventRepository.deleteAll();
        paymentRepository.deleteAll();
        orderRepository.deleteAll();
        InMemoryIdempotencyKeys.expire(idempotencyGuard, KEY);
        jdbcTemplate.update("update wallets set balance = 100000");
        jdbcTemplate.execute("alter table orders alter column id restart with " + FIRST_ORDER_ID);

        orderA = orderService.create(new CreateOrderRequest(DEMO_USER_ID, 10_000L)).orderId();
        orderB = orderService.create(new CreateOrderRequest(DEMO_USER_ID, 20_000L)).orderId();
        assertThat(orderA).isGreaterThan(127L);
    }

    @Test
    void liveKeyWithSameOrderReturnsExistingPayment() throws Exception {
        PaymentResponse paymentA = approveOrderA();

        assertReturnsExistingPayment(paymentA);
    }

    @Test
    void liveKeyWithDifferentOrderIsRejected() throws Exception {
        PaymentResponse paymentA = approveOrderA();

        assertRejectedWithoutSideEffects(paymentA);
    }

    @Test
    void reclaimedKeyWithSameOrderReturnsExistingPayment() throws Exception {
        PaymentResponse paymentA = approveOrderA();
        expireKey();

        assertReturnsExistingPayment(paymentA);
    }

    @Test
    void reclaimedKeyWithDifferentOrderIsRejected() throws Exception {
        PaymentResponse paymentA = approveOrderA();
        expireKey();

        assertRejectedWithoutSideEffects(paymentA);

        // 거절된 요청이 선점한 키가 남지 않아 원래 주문은 계속 기존 결과를 받을 수 있다.
        assertReturnsExistingPayment(paymentA);
    }

    @Test
    void keyInProgressIsReportedAsDuplicateEvenForDifferentOrder() throws Exception {
        // 첫 요청의 결제가 저장되기 전에는 비교할 주문 ID가 없어 주문이 달라도 409를 받는다.
        assertThat(idempotencyGuard.claim(KEY)).isPresent();

        approve(orderB)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_PAYMENT_REQUEST"));
        assertThat(paymentRepository.count()).isZero();
    }

    private PaymentResponse approveOrderA() {
        PaymentResponse payment = paymentService.approve(new ApprovePaymentRequest(orderA, KEY));
        assertThat(payment.status()).isEqualTo(PaymentStatus.APPROVED);
        return payment;
    }

    /**
     * TTL 만료로 키가 사라진 상태를 만든다. DB의 결제 기록은 그대로 남는다.
     */
    private void expireKey() {
        InMemoryIdempotencyKeys.expire(idempotencyGuard, KEY);
    }

    private void assertReturnsExistingPayment(PaymentResponse paymentA) throws Exception {
        approve(orderA)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentId").value(paymentA.paymentId()))
                .andExpect(jsonPath("$.orderId").value(orderA))
                .andExpect(jsonPath("$.status").value("APPROVED"));
        assertOnlyOrderAIsPaid(paymentA);
    }

    private void assertRejectedWithoutSideEffects(PaymentResponse paymentA) throws Exception {
        String body = approve(orderB)
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_MISMATCH"))
                .andExpect(jsonPath("$.paymentId").doesNotExist())
                .andExpect(jsonPath("$.orderId").doesNotExist())
                .andReturn().getResponse().getContentAsString();

        // 오류 메시지로도 기존 주문 번호를 알려 주지 않는다.
        assertThat(body).doesNotContain("orderId=" + orderA);
        assertOnlyOrderAIsPaid(paymentA);
    }

    private void assertOnlyOrderAIsPaid(PaymentResponse paymentA) {
        assertThat(paymentRepository.findAll()).singleElement().satisfies(payment -> {
            assertThat(payment.getId()).isEqualTo(paymentA.paymentId());
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.APPROVED);
        });
        assertThat(paymentEventRepository.findByPaymentIdOrderByIdAsc(paymentA.paymentId())).hasSize(3);
        assertThat(walletRepository.findByUserId(DEMO_USER_ID).orElseThrow().getBalance()).isEqualTo(90_000L);
        assertThat(orderRepository.findById(orderA).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(orderRepository.findById(orderB).orElseThrow().getStatus()).isEqualTo(OrderStatus.CREATED);
    }

    private ResultActions approve(Long orderId) throws Exception {
        return mockMvc.perform(post("/api/payments/approve")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"orderId": %d, "idempotencyKey": "%s"}
                        """.formatted(orderId, KEY)));
    }
}
