package dev.bankdemo.exception;

import dev.bankdemo.model.ErrorCategory;
import dev.bankdemo.model.Result;

/** Base exception for all domain, validation, idempotency, and technical banking errors. */
public abstract class BankingException extends Exception {
    private final ErrorCategory category;
    private final String reason;
    private final Result.Outcome outcome;
    private final int httpStatus;

    protected BankingException(ErrorCategory category, String reason, Result.Outcome outcome, int httpStatus) {
        super(reason);
        this.category = category;
        this.reason = reason;
        this.outcome = outcome;
        this.httpStatus = httpStatus;
    }

    protected BankingException(ErrorCategory category, String reason, Result.Outcome outcome, int httpStatus, Throwable cause) {
        super(reason, cause);
        this.category = category;
        this.reason = reason;
        this.outcome = outcome;
        this.httpStatus = httpStatus;
    }

    public ErrorCategory category() {
        return category;
    }

    public String reason() {
        return reason;
    }

    public Result.Outcome outcome() {
        return outcome;
    }

    public int httpStatus() {
        return httpStatus;
    }
}
