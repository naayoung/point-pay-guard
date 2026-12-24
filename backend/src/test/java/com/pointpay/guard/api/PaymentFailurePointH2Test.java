package com.pointpay.guard.api;

import com.pointpay.guard.infrastructure.memory.InMemoryIdempotencyKeys;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.context.ActiveProfiles;

/** H2와 JVM 메모리 기반 멱등성/락 구현(demo 프로필)으로 실행한다. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties =
        "spring.datasource.url=jdbc:h2:mem:payment-failure-point;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE")
@ActiveProfiles("demo")
class PaymentFailurePointH2Test extends PaymentFailurePointTestSupport {

    // 메모리 구현에는 TTL이 없으므로 키를 직접 지워 만료 뒤의 상태만 만든다.
    @Override
    protected void expireKey(String idempotencyKey) {
        InMemoryIdempotencyKeys.expire(idempotencyGuard, idempotencyKey);
    }
}
