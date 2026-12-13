package com.revertpay.exception;

/**
 * A looked-up aggregate does not exist.
 *
 * <p>HTTP 404, not 500. This was the most visible symptom of throwing bare
 * {@code RuntimeException} from the service layer: a request for a non-existent escrow
 * was reported as a server fault, and every occurrence wrote a full stack trace to the
 * error log, burying real failures.
 */
public class ResourceNotFoundException extends RuntimeException {
    public ResourceNotFoundException(String message) {
        super(message);
    }

    public static ResourceNotFoundException escrow(Long id) {
        return new ResourceNotFoundException("Escrow transaction not found: " + id);
    }

    public static ResourceNotFoundException account(String accountNumber) {
        return new ResourceNotFoundException("Account not found: " + accountNumber);
    }
}