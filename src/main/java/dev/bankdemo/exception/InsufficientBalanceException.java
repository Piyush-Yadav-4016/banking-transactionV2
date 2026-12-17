package dev.bankdemo.exception;

import dev.bankdemo.model.ErrorCategory;

/** Thrown when a withdrawal or transfer exceeds the available account balance. */
public final class InsufficientBalanceException extends InvalidTransactionException {
    public InsufficientBalanceException() {
        super(ErrorCategory.BUSINESS_RULE, "INSUFFICIENT_BALANCE");
    }
}
