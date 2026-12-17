package dev.bankdemo.exception;

import dev.bankdemo.model.ErrorCategory;

/** Thrown when a referenced source or destination account does not exist. */
public final class AccountNotFoundException extends InvalidTransactionException {
    public AccountNotFoundException() {
        super(ErrorCategory.VALIDATION, "ACCOUNT_NOT_FOUND");
    }
}
