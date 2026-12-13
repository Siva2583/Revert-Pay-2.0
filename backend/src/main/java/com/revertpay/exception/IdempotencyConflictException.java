package com.revertpay.exception;

/**
 * An idempotency key was replayed with a different request body.
 *
 * <p>HTTP 409: the key is valid and known, but the payload contradicts the original
 * request, so the server refuses to guess which one the client meant.
 */
public class IdempotencyConflictException extends RuntimeException {
    public IdempotencyConflictException(String message) {
        super(message);
    }
}