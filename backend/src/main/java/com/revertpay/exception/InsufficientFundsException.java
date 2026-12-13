package com.revertpay.exception;

/**
 * The source account cannot cover the requested amount.
 *
 * <p>Distinct from a generic {@code IllegalArgumentException} because the HTTP answer is
 * {@code 409 Conflict}: the request is well-formed and the caller is authorised, but the
 * account state does not permit it. Retrying without changing the balance will fail again.
 */
public class InsufficientFundsException extends RuntimeException {
    public InsufficientFundsException(String message) {
        super(message);
    }
}