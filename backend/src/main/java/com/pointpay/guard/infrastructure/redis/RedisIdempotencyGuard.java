package com.pointpay.guard.infrastructure.redis;

import com.pointpay.guard.service.redis.IdempotencyGuard;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
@Profile("!demo")
public class RedisIdempotencyGuard implements IdempotencyGuard {

    private static final String KEY_PREFIX = "payment:idempotency:";
    private static final String PROCESSING_PREFIX = "PROCESSING:";
    // 값을 비교하는 것과 바꾸는 것 사이에 다른 요청이 끼어들지 못하도록 스크립트 하나로 실행한다.
    private static final DefaultRedisScript<Long> COMPLETE_SCRIPT = new DefaultRedisScript<>(
            "local current = redis.call('get', KEYS[1]) "
                    + "if current == false or current == ARGV[1] then "
                    + "redis.call('set', KEYS[1], ARGV[2], 'PX', ARGV[3]) return 1 "
                    + "else return 0 end",
            Long.class
    );
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then "
                    + "return redis.call('del', KEYS[1]) "
                    + "else return 0 end",
            Long.class
    );

    private final StringRedisTemplate redisTemplate;
    private final PointPayRedisProperties properties;

    public RedisIdempotencyGuard(StringRedisTemplate redisTemplate, PointPayRedisProperties properties) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
    }

    @Override
    public Optional<String> claim(String idempotencyKey) {
        String token = UUID.randomUUID().toString();
        // SETNX 성격의 setIfAbsent로 최초 요청만 처리 중 상태를 선점한다.
        // 시간 초과로 실패한 선점도 Redis에서는 나중에 실행될 수 있고, 그 키는 아무도 해제하지 않는다.
        // 그래서 처리 중인 키는 완료된 키보다 훨씬 짧게 둔다. 처리보다 먼저 만료되어도 DB가 중복 결제를 막는다.
        boolean claimed = Boolean.TRUE.equals(redisTemplate.opsForValue()
                .setIfAbsent(key(idempotencyKey), PROCESSING_PREFIX + token, properties.getIdempotencyProcessingTtl()));
        return claimed ? Optional.of(token) : Optional.empty();
    }

    @Override
    public void complete(String idempotencyKey, String token, Long paymentId) {
        // 완료 후에는 같은 키로 재요청이 와도 기존 결제 결과를 조회할 수 있게 결제 id를 남긴다.
        redisTemplate.execute(
                COMPLETE_SCRIPT,
                List.of(key(idempotencyKey)),
                PROCESSING_PREFIX + token,
                "PAYMENT:" + paymentId,
                String.valueOf(properties.getIdempotencyTtl().toMillis())
        );
    }

    @Override
    public void release(String idempotencyKey, String token) {
        redisTemplate.execute(RELEASE_SCRIPT, List.of(key(idempotencyKey)), PROCESSING_PREFIX + token);
    }

    private String key(String idempotencyKey) {
        return KEY_PREFIX + idempotencyKey;
    }
}
