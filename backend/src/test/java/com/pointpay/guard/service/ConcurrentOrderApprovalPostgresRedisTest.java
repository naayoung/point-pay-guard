package com.pointpay.guard.service;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * 실제 PostgreSQL과 Redis(local 프로필)로 실행한다. 두 서버가 필요하므로 환경변수로 켤 때만 동작한다.
 * 개발용 데이터와 섞이지 않도록 전용 스키마(종료 시 삭제)와 Redis 15번 DB를 쓴다.
 */
@EnabledIfEnvironmentVariable(named = "POINTPAY_POSTGRES_TEST", matches = "true")
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.default_schema=concurrent_order_approval_test",
        "spring.jpa.properties.hibernate.hbm2ddl.create_namespaces=true",
        "spring.data.redis.database=15"
})
@ActiveProfiles("local")
class ConcurrentOrderApprovalPostgresRedisTest extends ConcurrentOrderApprovalTestSupport {
}
