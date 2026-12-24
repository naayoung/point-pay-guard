package com.pointpay.guard.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.pointpay.guard.api.dto.CreateOrderRequest;
import com.pointpay.guard.domain.payment.Payment;
import com.pointpay.guard.domain.payment.PaymentStatus;
import com.pointpay.guard.domain.user.PointUser;
import com.pointpay.guard.domain.wallet.Wallet;
import com.pointpay.guard.repository.PaymentRepository;
import com.pointpay.guard.repository.UserRepository;
import com.pointpay.guard.repository.WalletRepository;
import com.pointpay.guard.service.OrderService;
import com.pointpay.guard.service.PaymentTransactionService;
import com.pointpay.guard.service.redis.IdempotencyGuard;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 승인 처리가 특정 지점에서 끊겼을 때, 같은 키의 재요청이 중복 결제 없이 회복되는지 검증한다.
 * 실제 HTTP로 요청해 처리되지 않은 예외의 응답 상태까지 확인한다. 실행 환경은 하위 클래스가 정한다.
 */
abstract class PaymentFailurePointTestSupport {

    private static final long INITIAL_BALANCE = 100_000L;
    private static final long ORDER_AMOUNT = 10_000L;

    @LocalServerPort
    private int port;

    // 평소에는 실제 구현이 동작하고, 장애를 재현하는 테스트에서만 지정한 호출이 실패한다.
    @MockitoSpyBean
    protected IdempotencyGuard idempotencyGuard;

    @MockitoSpyBean
    protected PaymentTransactionService paymentTransactionService;

    @Autowired
    private OrderService orderService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private WalletRepository walletRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    private Long userId;
    protected Long orderId;
    protected String key;

    /** 선점한 키가 TTL로 사라진 상태를 만든다. */
    protected abstract void expireKey(String idempotencyKey) throws Exception;

    @BeforeEach
    void setUp() {
        PointUser user = userRepository.save(new PointUser("failure-point-" + UUID.randomUUID()));
        walletRepository.save(new Wallet(user, INITIAL_BALANCE));
        userId = user.getId();
        orderId = orderService.create(new CreateOrderRequest(userId, ORDER_AMOUNT)).orderId();
        key = "key-" + UUID.randomUUID();
    }

    @Test
    void keyLeftByCrashedRequestBlocksUntilExpiryThenApprovesOnce() throws Exception {
        // 프로세스가 선점 직후 종료되어 해제 코드가 실행되지 않은 상태와 같다.
        assertThat(idempotencyGuard.claim(key)).isPresent();

        HttpResponse<String> beforeExpiry = approve(key);
        assertThat(beforeExpiry.statusCode()).isEqualTo(409);
        assertThat(beforeExpiry.body()).contains("DUPLICATE_PAYMENT_REQUEST");
        assertThat(paymentsOfOrder()).isEmpty();
        assertThat(balance()).isEqualTo(INITIAL_BALANCE);

        expireKey(key);

        assertThat(approve(key).statusCode()).isEqualTo(200);
        assertPaidOnce();
    }

    @Test
    void committedPaymentIsReturnedWhenCompleteFailed() throws Exception {
        doThrow(new QueryTimeoutException("키 저장소 응답 없음")).when(idempotencyGuard).complete(anyString(), anyString(), any());

        HttpResponse<String> response = approve(key);

        // 완료 기록에 실패해도 이미 커밋된 결제 결과를 그대로 받는다.
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"APPROVED\"");
        Payment committed = assertPaidOnce();
        assertThat(response.body()).contains("\"paymentId\":" + committed.getId() + ",");

        // 키는 해제하지 않으므로 만료될 때까지 처리 중으로 남고, 재요청은 DB의 기존 결제를 받는다.
        reset(idempotencyGuard);
        assertThat(idempotencyGuard.claim(key)).isEmpty();
        assertRetryReturns(committed);

        // 키가 만료된 뒤에도 새로 결제하지 않는다.
        expireKey(key);
        assertRetryReturns(committed);
    }

    @Test
    void failureBeforeCommitReturnsErrorAndReleasesKey() throws Exception {
        doThrow(new QueryTimeoutException("DB 응답 없음")).when(paymentTransactionService).approve(any());

        assertThat(approve(key).statusCode()).isEqualTo(500);
        assertThat(paymentsOfOrder()).isEmpty();
        assertThat(balance()).isEqualTo(INITIAL_BALANCE);

        // 키가 해제되어 같은 키로 바로 다시 결제할 수 있다.
        reset(paymentTransactionService);
        assertThat(approve(key).statusCode()).isEqualTo(200);
        assertPaidOnce();
    }

    @Test
    void failureBeforeCommitKeepsOriginalErrorWhenReleaseFailed() throws Exception {
        doThrow(new QueryTimeoutException("키 저장소 응답 없음")).when(idempotencyGuard).release(anyString(), anyString());
        Long existingOrderId = orderId;
        orderId = Long.MAX_VALUE;

        HttpResponse<String> response = approve(key);

        // 키 해제 실패가 원래의 404를 500으로 덮지 않는다.
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).contains("ORDER_NOT_FOUND");

        // 해제하지 못한 키는 만료될 때까지 409로 막히고, 만료되면 결제할 수 있다.
        reset(idempotencyGuard);
        orderId = existingOrderId;
        assertThat(approve(key).statusCode()).isEqualTo(409);
        expireKey(key);
        assertThat(approve(key).statusCode()).isEqualTo(200);
        assertPaidOnce();
    }

    @Test
    void approvedOrderRejectsNewKey() throws Exception {
        assertThat(approve(key).statusCode()).isEqualTo(200);

        HttpResponse<String> response = approve("new-" + key);

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(response.body()).contains("INVALID_ORDER_STATE");
        assertPaidOnce();
    }

    private void assertRetryReturns(Payment committed) throws Exception {
        HttpResponse<String> retry = approve(key);
        assertThat(retry.statusCode()).isEqualTo(200);
        assertThat(retry.body()).contains("\"paymentId\":" + committed.getId() + ",");
        assertPaidOnce();
    }

    protected Payment assertPaidOnce() {
        assertThat(balance()).isEqualTo(INITIAL_BALANCE - ORDER_AMOUNT);
        List<Payment> payments = paymentsOfOrder();
        assertThat(payments).singleElement()
                .satisfies(payment -> assertThat(payment.getStatus()).isEqualTo(PaymentStatus.APPROVED));
        return payments.get(0);
    }

    protected List<Payment> paymentsOfOrder() {
        return paymentRepository.findAll().stream()
                .filter(payment -> payment.getOrder().getId().equals(orderId))
                .toList();
    }

    private long balance() {
        return walletRepository.findByUserId(userId).orElseThrow().getBalance();
    }

    protected HttpResponse<String> approve(String idempotencyKey) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/payments/approve"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"orderId": %d, "idempotencyKey": "%s"}
                        """.formatted(orderId, idempotencyKey)))
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
