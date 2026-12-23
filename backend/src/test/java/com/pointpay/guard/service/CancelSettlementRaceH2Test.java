package com.pointpay.guard.service;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/** H2와 JVM 메모리 기반 멱등성/락 구현(demo 프로필)으로 실행한다. */
@SpringBootTest(properties =
        "spring.datasource.url=jdbc:h2:mem:cancel-settlement-race;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE")
@ActiveProfiles("demo")
class CancelSettlementRaceH2Test extends CancelSettlementRaceTestSupport {

    @Override
    protected String currentSessionSql() {
        return "select session_id()";
    }

    @Override
    protected String blockedStatementsSql() {
        return "select executing_statement from information_schema.sessions where blocker_id = ?";
    }
}
