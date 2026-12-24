package com.pointpay.guard.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** 앞선 트랜잭션을 연 채로 뒤 작업을 시작하고, 뒤 작업이 정말 그 트랜잭션을 기다리는지 DB에서 확인한다. */
abstract class LockWaitTestSupport {

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    /** 현재 연결의 DB 세션 ID를 돌려주는 SQL. */
    protected abstract String currentSessionSql();

    /** 지정한 세션 때문에 잠금을 기다리는 다른 세션이 실행 중인 SQL을 찾는 SQL. */
    protected abstract String blockedStatementsSql();

    @AfterEach
    void stopExecutor() {
        executor.shutdownNow();
    }

    /** 앞선 트랜잭션 안에서 호출한다. 기다리는 SQL이 checkStatement를 만족해야만 정상으로 끝난다. */
    protected <T> Future<T> startAndAwaitBlocked(Callable<T> action, Consumer<String> checkStatement) {
        Object blockerSession = jdbcTemplate.queryForObject(currentSessionSql(), Object.class);
        Future<T> future = executor.submit(action);
        checkStatement.accept(awaitBlockedStatement(blockerSession, future));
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
}
