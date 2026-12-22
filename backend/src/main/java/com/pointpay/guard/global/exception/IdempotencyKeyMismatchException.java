package com.pointpay.guard.global.exception;

public class IdempotencyKeyMismatchException extends BusinessException {

    public IdempotencyKeyMismatchException(ErrorCode errorCode, String message) {
        super(errorCode, message);
    }
}
