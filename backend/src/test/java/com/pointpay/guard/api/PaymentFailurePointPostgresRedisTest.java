package com.pointpay.guard.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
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

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Override
    protected void expireKey(String idempotencyKey) throws Exception {
        String redisKey = "payment:idempotency:" + idempotencyKey;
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
