package com.pointpay.guard.infrastructure.memory;

import com.pointpay.guard.service.redis.IdempotencyGuard;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("demo")
public class InMemoryIdempotencyGuard implements IdempotencyGuard {

    private static final String PROCESSING_PREFIX = "PROCESSING:";

    private final ConcurrentMap<String, String> idempotencyKeys = new ConcurrentHashMap<>();

    @Override
    public Optional<String> claim(String idempotencyKey) {
        String token = UUID.randomUUID().toString();
        boolean claimed = idempotencyKeys.putIfAbsent(idempotencyKey, PROCESSING_PREFIX + token) == null;
        return claimed ? Optional.of(token) : Optional.empty();
    }

    @Override
    public void complete(String idempotencyKey, String token, Long paymentId) {
        idempotencyKeys.compute(idempotencyKey, (key, current) ->
                current == null || current.equals(PROCESSING_PREFIX + token) ? "PAYMENT:" + paymentId : current);
    }

    @Override
    public void release(String idempotencyKey, String token) {
        idempotencyKeys.remove(idempotencyKey, PROCESSING_PREFIX + token);
    }
}
