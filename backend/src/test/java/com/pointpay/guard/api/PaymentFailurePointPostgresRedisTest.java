package com.pointpay.guard.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 실제 PostgreSQL과 Redis(local 프로필)로 실행한다.
 * 개발용 데이터와 섞이지 않도록 전용 스키마(종료 시 삭제)와 Redis 15번 DB를 쓴다.
 */
@EnabledIfEnvironmentVariable(named = "POINTPAY_POSTGRES_TEST", matches = "true")
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.default_schema=payment_failure_point_test",
        "spring.jpa.properties.hibernate.hbm2ddl.create_namespaces=true",
        "spring.data.redis.database=15"
})
@ActiveProfiles("local")
class PaymentFailurePointPostgresRedisTest extends PaymentFailurePointTestSupport {

    private static final Duration PROCESSING_KEY_LIMIT = Duration.ofSeconds(30);

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Test
    void claimExecutedAfterTimeoutBlocksRetryOnlyBriefly() throws Exception {
        // 명령 제한 시간(2초)보다 오래 멈춰서, 실패로 끝난 선점 명령이 Redis가 돌아온 뒤 실행되게 한다.
        pauseRedis(Duration.ofSeconds(3));

        assertThat(approve(key).statusCode()).isEqualTo(500);
        awaitKeyExists(key);

        // 처리하는 요청이 없는데도 키가 남아 막히지만, 짧은 시간 안에 풀려야 한다.
        assertThat(approve(key).statusCode()).isEqualTo(409);
        assertThat(redisTemplate.getExpire(redisKey(key))).isBetween(1L, PROCESSING_KEY_LIMIT.toSeconds());

        expireKey(key);
        assertThat(approve(key).statusCode()).isEqualTo(200);
        assertPaidOnce();
    }

    @Test
    void completedKeyOutlivesProcessingLimit() throws Exception {
        assertThat(approve(key).statusCode()).isEqualTo(200);

        assertThat(redisTemplate.opsForValue().get(redisKey(key))).startsWith("PAYMENT:");
        assertThat(redisTemplate.getExpire(redisKey(key))).isGreaterThan(Duration.ofMinutes(9).toSeconds());
    }

    @Test
    void processingKeyExpiredBeforeCommitStillPaysOnce() throws Exception {
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch resumeFirst = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (first.getAndSet(false)) {
                firstEntered.countDown();
                assertThat(resumeFirst.await(20, TimeUnit.SECONDS)).isTrue();
            }
            return invocation.callRealMethod();
        }).when(paymentTransactionService).approve(any());

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<HttpResponse<String>> slow = executor.submit(() -> approve(key));
            assertThat(firstEntered.await(10, TimeUnit.SECONDS)).isTrue();

            // 처리가 길어져 Redis의 키와 주문 락이 모두 먼저 만료된 상태에서 같은 키가 다시 들어온다.
            expireKey(key);
            redisTemplate.delete("lock:order:" + orderId);
            HttpResponse<String> retry = approve(key);
            assertThat(retry.statusCode()).isEqualTo(200);

            resumeFirst.countDown();
            HttpResponse<String> resumed = slow.get(10, TimeUnit.SECONDS);
            assertThat(resumed.statusCode()).isEqualTo(200);
            String paymentId = "\"paymentId\":" + assertPaidOnce().getId() + ",";
            assertThat(retry.body()).contains(paymentId);
            assertThat(resumed.body()).contains(paymentId);
        } finally {
            resumeFirst.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void lateFailureKeepsProcessingKeyOfNewerRequest() throws Exception {
        failAfterKeyExpired(() -> {
            // 같은 키의 새 요청이 선점하고 아직 처리 중인 상태를 만든다.
            assertThat(idempotencyGuard.claim(key)).isPresent();
        });

        assertThat(keyExists(key)).isTrue();
        assertThat(approve(key).statusCode()).isEqualTo(409);
        assertThat(paymentsOfOrder()).isEmpty();
    }

    @Test
    void lateCompleteKeepsKeyOfNewerRequest() throws Exception {
        String oldToken = idempotencyGuard.claim(key).orElseThrow();
        expireKey(key);
        String newToken = idempotencyGuard.claim(key).orElseThrow();

        idempotencyGuard.complete(key, oldToken, 1L);
        assertThat(redisTemplate.opsForValue().get(redisKey(key))).isEqualTo("PROCESSING:" + newToken);

        // 새 요청이 끝난 뒤에는 앞 요청의 어떤 처리도 완료 기록을 바꾸지 않는다.
        idempotencyGuard.complete(key, newToken, 2L);
        idempotencyGuard.complete(key, oldToken, 1L);
        idempotencyGuard.release(key, oldToken);
        assertThat(redisTemplate.opsForValue().get(redisKey(key))).isEqualTo("PAYMENT:2");
    }

    @Test
    void lateFailureKeepsCompletedKeyOfNewerRequest() throws Exception {
        failAfterKeyExpired(() -> assertThat(approve(key).statusCode()).isEqualTo(200));

        String completed = "PAYMENT:" + assertPaidOnce().getId();
        assertThat(redisTemplate.opsForValue().get(redisKey(key))).isEqualTo(completed);
    }

    /** 첫 요청이 멈춘 사이에 키와 주문 락이 만료되고 newerRequest가 실행된 다음, 첫 요청이 실패로 끝난다. */
    private void failAfterKeyExpired(ThrowingRunnable newerRequest) throws Exception {
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch failFirst = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (first.getAndSet(false)) {
                firstEntered.countDown();
                assertThat(failFirst.await(20, TimeUnit.SECONDS)).isTrue();
                throw new QueryTimeoutException("DB 응답 없음");
            }
            return invocation.callRealMethod();
        }).when(paymentTransactionService).approve(any());

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<HttpResponse<String>> slow = executor.submit(() -> approve(key));
            assertThat(firstEntered.await(10, TimeUnit.SECONDS)).isTrue();
            expireKey(key);
            redisTemplate.delete("lock:order:" + orderId);
            newerRequest.run();

            failFirst.countDown();
            assertThat(slow.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(500);
        } finally {
            failFirst.countDown();
            executor.shutdownNow();
        }
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private void pauseRedis(Duration duration) {
        redisTemplate.execute((RedisCallback<Object>) connection -> connection.execute(
                "CLIENT",
                "PAUSE".getBytes(StandardCharsets.UTF_8),
                String.valueOf(duration.toMillis()).getBytes(StandardCharsets.UTF_8)
        ));
    }

    private void awaitKeyExists(String idempotencyKey) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (!keyExists(idempotencyKey)) {
            assertThat(Instant.now()).as("선점 명령이 뒤늦게 실행되지 않음").isBefore(deadline);
            Thread.sleep(100L);
        }
    }

    private boolean keyExists(String idempotencyKey) {
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(redisKey(idempotencyKey)));
        } catch (QueryTimeoutException e) {
            // Redis가 아직 멈춰 있다.
            return false;
        }
    }

    private String redisKey(String idempotencyKey) {
        return "payment:idempotency:" + idempotencyKey;
    }

    @Override
    protected void expireKey(String idempotencyKey) throws Exception {
        String redisKey = redisKey(idempotencyKey);
        // 선점할 때 TTL이 걸렸는지 확인하고, 만료 전 검증이 끝난 지금 남은 시간만 줄여 실제로 만료시킨다.
        assertThat(redisTemplate.getExpire(redisKey)).isPositive();
        assertThat(redisTemplate.expire(redisKey, Duration.ofMillis(200))).isTrue();

        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (Boolean.TRUE.equals(redisTemplate.hasKey(redisKey))) {
            assertThat(Instant.now()).as("키가 만료되지 않음").isBefore(deadline);
            Thread.sleep(100L);
        }
    }
}
