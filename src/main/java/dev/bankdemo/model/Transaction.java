package dev.bankdemo.model;

/** Canonical transaction view joined with failure metadata when present. */
public record Transaction(
        String transactionId,
        String operation,
        String source,
        String destination,
        String amount,
        String channel,
        String status,
        String errorCategory,
        String reason,
        String createdAt,
        String completedAt) {}
