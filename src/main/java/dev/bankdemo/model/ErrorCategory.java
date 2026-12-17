package dev.bankdemo.model;

/** High-level error classification for rejected, conflicted, and failed transactions. */
public enum ErrorCategory {
    VALIDATION,
    BUSINESS_RULE,
    IDEMPOTENCY,
    TECHNICAL
}
