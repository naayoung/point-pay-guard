package com.pointpay.guard.service;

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
        "spring.jpa.properties.hibernate.default_schema=cancel_settlement_race_test",
        "spring.jpa.properties.hibernate.hbm2ddl.create_namespaces=true",
        "spring.data.redis.database=15"
})
@ActiveProfiles("local")
class CancelSettlementRacePostgresRedisTest extends CancelSettlementRaceTestSupport {

    @Override
    protected String currentSessionSql() {
        return "select pg_backend_pid()";
    }

    @Override
    protected String blockedStatementsSql() {
        return "select query from pg_stat_activity where ? = any(pg_blocking_pids(pid))";
    }
}
