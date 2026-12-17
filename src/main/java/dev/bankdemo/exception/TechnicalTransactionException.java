package dev.bankdemo.exception;

import dev.bankdemo.model.ErrorCategory;
import dev.bankdemo.model.Result;

/** Thrown on database or infrastructure failures during transaction execution. */
public final class TechnicalTransactionException extends BankingException {
    public TechnicalTransactionException(String reason, Result.Outcome outcome, Throwable cause) {
        super(ErrorCategory.TECHNICAL, reason, outcome, outcome == Result.Outcome.UNRESOLVED ? 503 : 500, cause);
    }
}
