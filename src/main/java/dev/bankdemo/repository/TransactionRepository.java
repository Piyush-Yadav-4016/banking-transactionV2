package dev.bankdemo.repository;

import dev.bankdemo.model.Account;
import dev.bankdemo.model.ErrorCategory;
import dev.bankdemo.model.Request;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.UUID;

/** Persistence abstraction for transactional execution, idempotency, and auditing. */
public interface TransactionRepository {
    record Entry(String status, boolean samePayload) {}

    record FailureInfo(ErrorCategory errorCategory, String reason) {}

    @FunctionalInterface
    interface TransactionWork<T> {
        T execute(Session session) throws SQLException;
    }

    interface Session {
        Entry lockRequest(Request request) throws SQLException;

        FailureInfo failureInfo(String transactionId) throws SQLException;

        Account account(String id, boolean lock) throws SQLException;

        void changeBalance(String accountId, BigDecimal delta) throws SQLException;

        Object setSavepoint() throws SQLException;

        void rollback(Object savepoint) throws SQLException;

        void finish(String id, String sourceId, String destinationId, BigDecimal amount,
                    String status, ErrorCategory errorCategory, String reason) throws SQLException;

        void audit(String id, UUID correlationId, String operation,
                   String outcome, String reason, long elapsedMs) throws SQLException;
    }

    void reserve(Request request) throws SQLException;

    <T> T inTransaction(TransactionWork<T> work) throws SQLException;
}
