package com.pointpay.guard.service;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * H2와 JVM 메모리 기반 멱등성/락 구현(demo 프로필)으로 실행한다.
 * 다른 테스트와 데이터가 섞이지 않도록 별도의 H2 데이터베이스를 쓴다.
 */
@SpringBootTest(properties =
        "spring.datasource.url=jdbc:h2:mem:concurrent-order-approval;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE")
@ActiveProfiles("demo")
class ConcurrentOrderApprovalH2Test extends ConcurrentOrderApprovalTestSupport {
}
