package dev.bankdemo.model;

import java.util.UUID;

/** Canonical outcome returned by the transaction engine. */
public record Result(
        Outcome outcome,
        String canonicalStatus,
        ErrorCategory errorCategory,
        String reason,
        UUID correlationId) {

    public enum Outcome { SUCCESS, REJECTED, FAILED, REPLAY, CONFLICT, UNRESOLVED }

    public Result(Outcome outcome, String canonicalStatus, String reason, UUID correlationId) {
        this(outcome, canonicalStatus, null, reason, correlationId);
    }
}
