package com.pointpay.guard.service.redis;

import java.util.Optional;

/**
 * 같은 멱등성 키의 요청 중 하나만 처리에 들어가게 한다.
 * 처리 중인 키는 처리보다 먼저 만료될 수 있으므로, 선점마다 토큰을 주고 완료와 해제는 그 선점에만 반영한다.
 */
public interface IdempotencyGuard {

    /** 키를 선점하면 토큰을 돌려준다. 이미 처리 중이거나 완료된 키면 비어 있다. */
    Optional<String> claim(String idempotencyKey);

    /** 내 선점이 남아 있거나 키가 만료되어 없을 때만 완료로 기록한다. 다른 요청이 새로 선점한 키는 바꾸지 않는다. */
    void complete(String idempotencyKey, String token, Long paymentId);

    /** 내 선점이 남아 있을 때만 키를 지운다. */
    void release(String idempotencyKey, String token);
}
