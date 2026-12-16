package dev.bankdemo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static dev.bankdemo.Result.Outcome.*;
import static dev.bankdemo.TransactionStore.Account;

final class TransactionService {
    private static final Logger LOG = LoggerFactory.getLogger("dev.bankdemo.transactions");

    @FunctionalInterface
    interface TransferProbe {
        void afterDebit(Request request) throws SQLException;
    }

    private record Accounts(Account source, Account destination) {
        String sourceId() { return source == null ? null : source.id(); }
        String destinationId() { return destination == null ? null : destination.id(); }
    }

    private static class InvalidTransactionException extends Exception {
        InvalidTransactionException(String reason) { super(reason); }
    }

    private static final class AccountNotFoundException extends InvalidTransactionException {
        AccountNotFoundException() { super("ACCOUNT_NOT_FOUND"); }
    }

    private static final class InsufficientBalanceException extends InvalidTransactionException {
        InsufficientBalanceException() { super("INSUFFICIENT_BALANCE"); }
    }

    static final class DuplicateTransactionException extends Exception {
        private final String canonicalStatus;

        DuplicateTransactionException(String canonicalStatus) {
            super("DUPLICATE_ID_CONFLICT");
            this.canonicalStatus = canonicalStatus;
        }

        String canonicalStatus() {
            return canonicalStatus;
        }
    }

    private final DataSource dataSource;
    private final TransactionStore store = new TransactionStore();
    private final TransferProbe transferProbe;

    TransactionService(DataSource dataSource) {
        this(dataSource, request -> {});
    }

    TransactionService(DataSource dataSource, TransferProbe transferProbe) {
        this.dataSource = dataSource;
        this.transferProbe = transferProbe;
    }

    Result process(Request request) {
        long start = System.nanoTime();
        UUID correlation = UUID.randomUUID();
        Result result;
        try {
            if (request.hasValidId()) {
                // One autocommit statement makes the canonical request durable before execution.
                try (Connection connection = dataSource.getConnection()) {
                    store.reserve(connection, request);
                }
            }
            result = execute(request, correlation, start);
        } catch (SQLException error) {
            // A transport error can occur after PostgreSQL has committed. The same ID can
            // safely be retried to resolve a committed outcome or resume a pending request.
            String state = error.getSQLState();
            String reason = state != null && state.matches("[A-Z0-9]{5}") ? "DB_" + state : "DB_ERROR";
            result = new Result(UNRESOLVED, null, reason, correlation);
        }
        writeLog(request, result, start);
        return result;
    }

    private Result execute(Request request, UUID correlation, long start) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                Result result = decide(connection, request, correlation);
                store.audit(connection, request.hasValidId() ? request.id() : null, correlation,
                        safeOperation(request.operation()), result.outcome().name(), result.reason(), elapsed(start));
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

    private Result decide(Connection connection, Request request, UUID correlation) throws SQLException {
        if (!request.hasValidId()) return new Result(REJECTED, null, "INVALID_TRANSACTION_ID", correlation);

        var entry = store.lockRequest(connection, request);
        LOG.debug("tx_id={} correlation={} phase=canonical_locked status={}", request.id(), correlation, entry.status());
        try {
            if (!entry.samePayload()) throw new DuplicateTransactionException(entry.status());
        } catch (DuplicateTransactionException duplicate) {
            return new Result(CONFLICT, duplicate.canonicalStatus(), duplicate.getMessage(), correlation);
        }
        if (!entry.status().equals("PENDING")) {
            String reason = entry.status().equals("SUCCESS") ? null : store.failureReason(connection, request.id());
            return new Result(REPLAY, entry.status(), reason, correlation);
        }

        String validation = request.validationError();
        if (validation != null) {
            Accounts accounts = new Accounts(store.account(connection, request.source(), false),
                    store.account(connection, request.destination(), false));
            return finish(connection, request, accounts, REJECTED, validation, correlation);
        }

        Accounts accounts = lockAccounts(connection, request);
        try {
            checkAccounts(request, accounts);
        } catch (InvalidTransactionException rejection) {
            return finish(connection, request, accounts, REJECTED, rejection.getMessage(), correlation);
        }

        var savepoint = connection.setSavepoint();
        try {
            apply(connection, request, accounts);
        } catch (SQLException error) {
            connection.rollback(savepoint);
            return finish(connection, request, accounts, FAILED, "BALANCE_WRITE_FAILED", correlation);
        }
        return finish(connection, request, accounts, SUCCESS, null, correlation);
    }

    private Accounts lockAccounts(Connection connection, Request request) throws SQLException {
        if (request.source() == null) return new Accounts(null, store.account(connection, request.destination(), true));
        if (request.destination() == null) return new Accounts(store.account(connection, request.source(), true), null);
        if (request.source().compareTo(request.destination()) < 0) {
            return new Accounts(store.account(connection, request.source(), true),
                    store.account(connection, request.destination(), true));
        }
        Account destination = store.account(connection, request.destination(), true);
        return new Accounts(store.account(connection, request.source(), true), destination);
    }

    private static void checkAccounts(Request request, Accounts accounts) throws InvalidTransactionException {
        Account source = accounts.source();
        Account destination = accounts.destination();
        if ((request.source() != null && source == null) || (request.destination() != null && destination == null)) {
            throw new AccountNotFoundException();
        }
        if ((source != null && !source.active()) || (destination != null && !destination.active())) {
            throw new InvalidTransactionException("INACTIVE_ACCOUNT");
        }
        if (source != null && source.balance().compareTo(request.money()) < 0) throw new InsufficientBalanceException();
    }

    private void apply(Connection connection, Request request, Accounts accounts) throws SQLException {
        if (accounts.source() != null) store.changeBalance(connection, accounts.sourceId(), request.money().negate());
        if (accounts.destination() != null) {
            if (accounts.source() != null) transferProbe.afterDebit(request);
            store.changeBalance(connection, accounts.destinationId(), request.money());
        }
    }

    private Result finish(Connection connection, Request request, Accounts accounts, Result.Outcome outcome,
                          String reason, UUID correlation) throws SQLException {
        store.finish(connection, request.id(), accounts.sourceId(), accounts.destinationId(),
                request.money(), outcome.name(), reason);
        return new Result(outcome, outcome.name(), reason, correlation);
    }

    private static long elapsed(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    private static String safeOperation(String operation) {
        return switch (operation) {
            case "DEPOSIT", "WITHDRAWAL", "TRANSFER" -> operation;
            default -> "INVALID";
        };
    }

    private static String masked(String reference) {
        if (reference == null) return "-";
        if (!reference.matches("[A-Za-z0-9_-]{4,64}")) return "***";
        return "***" + reference.substring(reference.length() - 2);
    }

    private static void writeLog(Request request, Result result, long start) {
        var event = switch (result.outcome()) {
            case SUCCESS, REPLAY -> LOG.atInfo();
            case REJECTED, CONFLICT -> LOG.atWarn();
            case FAILED, UNRESOLVED -> LOG.atError();
        };
        event.log("tx_id={} correlation={} source={} destination={} operation={} outcome={} canonical={} duration_ms={} error_category={}",
                request.hasValidId() ? request.id() : "-", result.correlationId(),
                masked(request.source()), masked(request.destination()), safeOperation(request.operation()),
                result.outcome(), result.canonicalStatus(), elapsed(start), result.reason());
    }
}
