package com.pointpay.guard.infrastructure.memory;

import com.pointpay.guard.service.redis.IdempotencyGuard;
import java.util.Map;
import org.springframework.test.util.ReflectionTestUtils;

/** 메모리 구현에는 TTL이 없으므로, 테스트에서 선점한 요청과 상관없이 키를 지워 만료된 상태를 만든다. */
public final class InMemoryIdempotencyKeys {

    private InMemoryIdempotencyKeys() {
    }

    public static void expire(IdempotencyGuard guard, String idempotencyKey) {
        ((Map<?, ?>) ReflectionTestUtils.getField(guard, "idempotencyKeys")).remove(idempotencyKey);
    }
}
