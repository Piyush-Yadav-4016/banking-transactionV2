package dev.bankdemo.exception;

import dev.bankdemo.model.ErrorCategory;
import dev.bankdemo.model.Result;

/** Thrown when a request fails syntactic, reference, or business-rule validation. */
public class InvalidTransactionException extends BankingException {
    public InvalidTransactionException(String reason) {
        super(ErrorCategory.VALIDATION, reason, Result.Outcome.REJECTED, 422);
    }

    public InvalidTransactionException(ErrorCategory category, String reason) {
        super(category, reason, Result.Outcome.REJECTED, 422);
    }
}
