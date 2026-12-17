package dev.bankdemo.repository;

import dev.bankdemo.model.Account;
import dev.bankdemo.model.Customer;
import dev.bankdemo.model.ErrorCategory;
import dev.bankdemo.model.Request;
import dev.bankdemo.model.Transaction;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** JDBC implementation of {@link TransactionRepository} plus account, customer, and cleanup queries. */
public final class JdbcTransactionRepository implements TransactionRepository {
    private final DataSource dataSource;

    public JdbcTransactionRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void reserve(Request request) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             var statement = connection.prepareStatement("""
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

    @Override
    public <T> T inTransaction(TransactionWork<T> work) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                T result = work.execute(new JdbcSession(connection));
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException error) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    error.addSuppressed(rollbackError);
                }
                throw error;
            }
        }
    }

    public List<Customer> listCustomers() throws SQLException {
        List<Customer> rows = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT customer_id, name, contact FROM customer ORDER BY customer_id");
             ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                rows.add(new Customer(
                        rs.getString("customer_id"),
                        rs.getString("name"),
                        rs.getString("contact")));
            }
        }
        return rows;
    }

    public Customer createCustomer(String customerId, String name, String contact) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO customer(customer_id, name, contact)
                     VALUES (?, ?, ?)
                     ON CONFLICT (customer_id) DO UPDATE SET name = EXCLUDED.name, contact = EXCLUDED.contact
                     """)) {
            statement.setString(1, customerId);
            statement.setString(2, name);
            statement.setString(3, contact);
            statement.executeUpdate();
        }
        return new Customer(customerId, name, contact);
    }

    public List<Account> listAccounts() throws SQLException {
        List<Account> rows = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT a.account_id, a.customer_id, c.name AS customer_name, c.contact AS customer_contact,
                            a.balance, a.active
                     FROM account a
                     JOIN customer c ON c.customer_id = a.customer_id
                     ORDER BY a.account_id
                     """);
             ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                rows.add(new Account(
                        rs.getString("account_id"),
                        rs.getString("customer_id"),
                        rs.getString("customer_name"),
                        rs.getString("customer_contact"),
                        rs.getBigDecimal("balance"),
                        rs.getBoolean("active")));
            }
        }
        return rows;
    }

    public Account createAccount(String accountId, String customerId, BigDecimal balance, boolean active) throws SQLException {
        if (balance == null || balance.signum() < 0) {
            throw new IllegalArgumentException("Initial balance must be non-negative");
        }
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO account(account_id, customer_id, balance, active)
                     VALUES (?, ?, ?, ?)
                     """)) {
            statement.setString(1, accountId);
            statement.setString(2, customerId);
            statement.setBigDecimal(3, balance);
            statement.setBoolean(4, active);
            statement.executeUpdate();
        }
        return new Account(accountId, customerId, null, null, balance, active);
    }

    public boolean setAccountActive(String accountId, boolean active) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE account SET active = ? WHERE account_id = ?")) {
            statement.setBoolean(1, active);
            statement.setString(2, accountId);
            return statement.executeUpdate() == 1;
        }
    }

    public List<Transaction> listTransactions(int limit) throws SQLException {
        List<Transaction> rows = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT t.transaction_id, t.operation, t.source_request, t.destination_request,
                            t.source_account_id, t.destination_account_id, t.amount, t.amount_request,
                            t.channel, t.status, f.error_category, f.reason, t.created_at, t.completed_at
                     FROM bank_transaction t
                     LEFT JOIN failed_transaction f ON f.transaction_id = t.transaction_id
                     ORDER BY t.created_at DESC, t.transaction_id
                     LIMIT ?
                     """)) {
            statement.setInt(1, limit);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    String source = firstNonNull(rs.getString("source_account_id"), rs.getString("source_request"));
                    String dest = firstNonNull(rs.getString("destination_account_id"), rs.getString("destination_request"));
                    var amount = rs.getBigDecimal("amount");
                    rows.add(new Transaction(
                            rs.getString("transaction_id"),
                            rs.getString("operation"),
                            source,
                            dest,
                            amount != null ? amount.toPlainString() : rs.getString("amount_request"),
                            rs.getString("channel"),
                            rs.getString("status"),
                            rs.getString("error_category"),
                            rs.getString("reason"),
                            rs.getString("created_at"),
                            rs.getString("completed_at")));
                }
            }
        }
        return rows;
    }

    public List<Map<String, Object>> listAudits(int limit) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT audit_id, transaction_id, correlation_id, happened_at,
                            operation, worker, outcome, reason, elapsed_ms
                     FROM transaction_audit
                     ORDER BY audit_id DESC
                     LIMIT ?
                     """)) {
            statement.setInt(1, limit);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("auditId", rs.getLong("audit_id"));
                    row.put("transactionId", rs.getString("transaction_id"));
                    row.put("correlationId", rs.getString("correlation_id"));
                    row.put("happenedAt", rs.getString("happened_at"));
                    row.put("operation", rs.getString("operation"));
                    row.put("worker", rs.getString("worker"));
                    row.put("outcome", rs.getString("outcome"));
                    row.put("reason", rs.getString("reason"));
                    row.put("elapsedMs", rs.getLong("elapsed_ms"));
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    public List<Request> findStuckPending(Duration olderThan) throws SQLException {
        List<Request> stuck = new ArrayList<>();
        long seconds = Math.max(1L, olderThan.toSeconds());
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT transaction_id, operation, source_request, destination_request, amount_request, channel
                     FROM bank_transaction
                     WHERE status = 'PENDING'
                       AND created_at < clock_timestamp() - make_interval(secs => ?)
                     ORDER BY created_at ASC
                     LIMIT 100
                     """)) {
            statement.setLong(1, seconds);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    stuck.add(new Request(
                            rs.getString("transaction_id"),
                            rs.getString("operation"),
                            rs.getString("source_request"),
                            rs.getString("destination_request"),
                            rs.getString("amount_request"),
                            rs.getString("channel")));
                }
            }
        }
        return stuck;
    }

    public int markStuckFailed(String transactionId, String reason) throws SQLException {
        return inTransaction(session -> {
            session.finish(transactionId, null, null, null, "FAILED", ErrorCategory.TECHNICAL, reason);
            session.audit(transactionId, UUID.randomUUID(), "CLEANUP", "FAILED", reason, 0L);
            return 1;
        });
    }

    private static String firstNonNull(String preferred, String fallback) {
        return preferred != null ? preferred : fallback;
    }

    private static final class JdbcSession implements Session {
        private final Connection connection;

        JdbcSession(Connection connection) {
            this.connection = connection;
        }

        @Override
        public Entry lockRequest(Request request) throws SQLException {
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

        @Override
        public FailureInfo failureInfo(String transactionId) throws SQLException {
            try (var statement = connection.prepareStatement(
                    "SELECT error_category, reason FROM failed_transaction WHERE transaction_id = ?")) {
                statement.setString(1, transactionId);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) return null;
                    String rawCategory = rows.getString(1);
                    ErrorCategory category = null;
                    if (rawCategory != null && !rawCategory.isBlank()) {
                        try {
                            category = ErrorCategory.valueOf(rawCategory);
                        } catch (IllegalArgumentException ignored) {
                            category = null;
                        }
                    }
                    return new FailureInfo(category, rows.getString(2));
                }
            }
        }

        @Override
        public Account account(String id, boolean lock) throws SQLException {
            if (id == null || id.length() > 64) return null;
            String sql = "SELECT account_id, customer_id, balance, active FROM account WHERE account_id = ?";
            if (lock) sql += " FOR NO KEY UPDATE";
            try (var statement = connection.prepareStatement(sql)) {
                statement.setString(1, id);
                try (var rows = statement.executeQuery()) {
                    return rows.next()
                            ? new Account(rows.getString(1), rows.getString(2), null, null,
                                    rows.getBigDecimal(3), rows.getBoolean(4))
                            : null;
                }
            }
        }

        @Override
        public void changeBalance(String accountId, BigDecimal delta) throws SQLException {
            try (var statement = connection.prepareStatement(
                    "UPDATE account SET balance = balance + ? WHERE account_id = ?")) {
                statement.setBigDecimal(1, delta);
                statement.setString(2, accountId);
                if (statement.executeUpdate() != 1) throw new SQLException("Unexpected account update count");
            }
        }

        @Override
        public Object setSavepoint() throws SQLException {
            return connection.setSavepoint();
        }

        @Override
        public void rollback(Object savepoint) throws SQLException {
            connection.rollback((Savepoint) savepoint);
        }

        @Override
        public void finish(String id, String sourceId, String destinationId, BigDecimal amount,
                           String status, ErrorCategory errorCategory, String reason) throws SQLException {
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
                    statement.setString(2, errorCategory == null ? null : errorCategory.name());
                    statement.setString(3, reason);
                    statement.executeUpdate();
                }
            }
        }

        @Override
        public void audit(String id, UUID correlationId, String operation,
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
}
