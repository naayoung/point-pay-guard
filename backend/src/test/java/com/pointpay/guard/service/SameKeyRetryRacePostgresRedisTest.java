package com.pointpay.guard.service;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pointpay.guard.api.dto.ApprovePaymentRequest;
import com.pointpay.guard.api.dto.PaymentResponse;
import com.pointpay.guard.global.exception.IdempotencyKeyMismatchException;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * 실제 PostgreSQL과 Redis(local 프로필)로 실행한다.
 * 개발용 데이터와 섞이지 않도록 전용 스키마(종료 시 삭제)와 Redis 15번 DB를 쓴다.
 */
@EnabledIfEnvironmentVariable(named = "POINTPAY_POSTGRES_TEST", matches = "true")
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.default_schema=same_key_retry_race_test",
        "spring.jpa.properties.hibernate.hbm2ddl.create_namespaces=true",
        "spring.data.redis.database=15"
})
@ActiveProfiles("local")
class SameKeyRetryRacePostgresRedisTest extends SameKeyRetryRaceTestSupport {

    // H2는 커밋되지 않은 같은 키를 기다리지 않고 바로 거절하므로 PostgreSQL에서만 확인한다.
    @Test
    void otherOrderWaitingForUncommittedKeyIsRejected() throws Exception {
        Long otherUserId = newUser();
        Long otherOrderId = newOrder(otherUserId);

        Future<PaymentResponse> other = transactionTemplate.execute(status -> {
            first = paymentTransactionService.approve(new ApprovePaymentRequest(orderId, key));
            return startAndAwaitBlocked(
                    () -> paymentService.approve(new ApprovePaymentRequest(otherOrderId, key)),
                    statement -> assertThat(statement)
                            .as("다른 주문은 같은 키를 저장하는 곳에서 기다려야 한다")
                            .startsWithIgnoringCase("insert")
                            .containsIgnoringCase("payments")
            );
        });

        assertThatThrownBy(() -> other.get(10, SECONDS)).hasCauseInstanceOf(IdempotencyKeyMismatchException.class);
        assertPaidOnce();
        assertThat(balanceOf(otherUserId)).isEqualTo(INITIAL_BALANCE);
        // 거절된 주문은 새 키로 결제할 수 있다.
        assertThat(paymentService.approve(new ApprovePaymentRequest(otherOrderId, "other-" + key)).orderId()).isEqualTo(otherOrderId);
    }

    @Override
    protected String currentSessionSql() {
        return "select pg_backend_pid()";
    }

    @Override
    protected String blockedStatementsSql() {
        return "select query from pg_stat_activity where ? = any(pg_blocking_pids(pid))";
    }
}
