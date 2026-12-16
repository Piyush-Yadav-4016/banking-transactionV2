package dev.bankdemo;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;

final class TransactionStore {
    record Entry(String status, boolean samePayload) {}
    record Account(String id, BigDecimal balance, boolean active) {}

    void reserve(Connection connection, Request request) throws SQLException {
        try (var statement = connection.prepareStatement("""
                INSERT INTO bank_transaction
                (transaction_id, operation, source_request, destination_request, amount_request, channel, status)
                VALUES (?, ?, ?, ?, ?, ?, 'PENDING')
                ON CONFLICT (transaction_id) DO NOTHING
                """)) {
            statement.setString(1, request.id());
            statement.setString(2, request.operation());
            statement.setString(3, request.source());
            statement.setString(4, request.destination());
            statement.setString(5, request.amount());
            statement.setString(6, request.channel());
            statement.executeUpdate();
        }
    }

    Entry lockRequest(Connection connection, Request request) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT t.* FROM bank_transaction t
                WHERE t.transaction_id = ? FOR UPDATE OF t
                """)) {
            statement.setString(1, request.id());
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) throw new SQLException("Reserved transaction disappeared");
                boolean same = request.operation().equals(rows.getString("operation"))
                        && Objects.equals(request.source(), rows.getString("source_request"))
                        && Objects.equals(request.destination(), rows.getString("destination_request"))
                        && request.amount().equals(rows.getString("amount_request"))
                        && request.channel().equals(rows.getString("channel"));
                return new Entry(rows.getString("status"), same);
            }
        }
    }

    // Read the failure reason after acquiring the canonical row lock. The locking statement's
    // READ COMMITTED snapshot can predate a concurrent processor's insert into failed_transaction.
    String failureReason(Connection connection, String transactionId) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT reason FROM failed_transaction WHERE transaction_id = ?")) {
            statement.setString(1, transactionId);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        }
    }

    Account account(Connection connection, String id, boolean lock) throws SQLException {
        if (id == null || id.length() > 64) return null;
        String sql = "SELECT account_id, balance, active FROM account WHERE account_id = ?";
        if (lock) sql += " FOR NO KEY UPDATE";
        try (var statement = connection.prepareStatement(sql)) {
            statement.setString(1, id);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? new Account(rows.getString(1), rows.getBigDecimal(2), rows.getBoolean(3)) : null;
            }
        }
    }

    void changeBalance(Connection connection, String accountId, BigDecimal delta) throws SQLException {
        try (var statement = connection.prepareStatement(
                "UPDATE account SET balance = balance + ? WHERE account_id = ?")) {
            statement.setBigDecimal(1, delta);
            statement.setString(2, accountId);
            if (statement.executeUpdate() != 1) throw new SQLException("Unexpected account update count");
        }
    }

    void finish(Connection connection, String id, String sourceId, String destinationId,
                BigDecimal amount, String status, String reason) throws SQLException {
        try (var statement = connection.prepareStatement("""
                UPDATE bank_transaction SET source_account_id = ?, destination_account_id = ?,
                    amount = ?, status = ?, completed_at = clock_timestamp()
                WHERE transaction_id = ? AND status = 'PENDING'
                """)) {
            statement.setString(1, sourceId);
            statement.setString(2, destinationId);
            statement.setBigDecimal(3, amount);
            statement.setString(4, status);
            statement.setString(5, id);
            if (statement.executeUpdate() != 1) throw new SQLException("Unexpected transaction update count");
        }
        if (reason != null) {
            try (var statement = connection.prepareStatement(
                    "INSERT INTO failed_transaction(transaction_id, error_category, reason) VALUES (?, ?, ?)")) {
                statement.setString(1, id);
                statement.setString(2, reason);
                statement.setString(3, reason);
                statement.executeUpdate();
            }
        }
    }

    void audit(Connection connection, String id, UUID correlationId, String operation,
               String outcome, String reason, long elapsedMs) throws SQLException {
        try (var statement = connection.prepareStatement("""
                INSERT INTO transaction_audit
                (transaction_id, correlation_id, operation, worker, outcome, reason, elapsed_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            statement.setString(1, id);
            statement.setObject(2, correlationId);
            statement.setString(3, operation);
            statement.setString(4, Thread.currentThread().getName());
            statement.setString(5, outcome);
            statement.setString(6, reason);
            statement.setLong(7, elapsedMs);
            statement.executeUpdate();
        }
    }
}
