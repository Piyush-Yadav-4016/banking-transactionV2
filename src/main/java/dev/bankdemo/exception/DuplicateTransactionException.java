package dev.bankdemo.exception;

import dev.bankdemo.model.ErrorCategory;
import dev.bankdemo.model.Result;

/** Thrown when an existing transaction ID is reused with a different payload. */
public final class DuplicateTransactionException extends BankingException {
    private final String canonicalStatus;

    public DuplicateTransactionException(String canonicalStatus) {
        super(ErrorCategory.IDEMPOTENCY, "DUPLICATE_ID_CONFLICT", Result.Outcome.CONFLICT, 409);
        this.canonicalStatus = canonicalStatus;
    }

    public String canonicalStatus() {
        return canonicalStatus;
    }
}
