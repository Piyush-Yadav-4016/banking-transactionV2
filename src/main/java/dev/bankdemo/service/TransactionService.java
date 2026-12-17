package dev.bankdemo.service;

import dev.bankdemo.exception.AccountNotFoundException;
import dev.bankdemo.exception.BankingException;
import dev.bankdemo.exception.DuplicateTransactionException;
import dev.bankdemo.exception.InsufficientBalanceException;
import dev.bankdemo.exception.InvalidTransactionException;
import dev.bankdemo.exception.TechnicalTransactionException;
import dev.bankdemo.model.Account;
import dev.bankdemo.model.ErrorCategory;
import dev.bankdemo.model.Request;
import dev.bankdemo.model.Result;
import dev.bankdemo.repository.JdbcTransactionRepository;
import dev.bankdemo.repository.TransactionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static dev.bankdemo.model.Result.Outcome.*;

/** Core banking transaction engine enforcing idempotency, row locking, and auditability. */
public final class TransactionService {
    private static final Logger LOG = LoggerFactory.getLogger("dev.bankdemo.transactions");

    @FunctionalInterface
    public interface TransferProbe {
        void afterDebit(Request request) throws SQLException;
    }

    private record Accounts(Account source, Account destination) {
        String sourceId() { return source == null ? null : source.id(); }
        String destinationId() { return destination == null ? null : destination.id(); }
    }

    private final TransactionRepository repository;
    private final TransferProbe transferProbe;
    private final TransactionMetrics metrics;

    public TransactionService(DataSource dataSource) {
        this(new JdbcTransactionRepository(dataSource), request -> {}, new TransactionMetrics());
    }

    public TransactionService(DataSource dataSource, TransferProbe transferProbe) {
        this(new JdbcTransactionRepository(dataSource), transferProbe, new TransactionMetrics());
    }

    public TransactionService(TransactionRepository repository) {
        this(repository, request -> {}, new TransactionMetrics());
    }

    public TransactionService(TransactionRepository repository, TransferProbe transferProbe, TransactionMetrics metrics) {
        this.repository = repository;
        this.transferProbe = transferProbe;
        this.metrics = metrics;
    }

    public TransactionMetrics metrics() {
        return metrics;
    }

    public Result process(Request request) {
        long start = System.nanoTime();
        UUID correlation = UUID.randomUUID();
        Result result;
        Throwable technicalCause = null;
        try {
            if (request.hasValidId()) {
                repository.reserve(request);
            }
            result = execute(request, correlation, start);
        } catch (SQLException error) {
            String state = error.getSQLState();
            String reason = state != null && state.matches("[A-Z0-9]{5}") ? "DB_" + state : "DB_ERROR";
            TechnicalTransactionException wrapped = new TechnicalTransactionException(reason, UNRESOLVED, error);
            technicalCause = wrapped;
            result = toResult(wrapped, null, correlation);
        }
        if (result.errorCategory() == ErrorCategory.TECHNICAL && technicalCause == null) {
            technicalCause = new TechnicalTransactionException(result.reason(), result.outcome(), null);
        }
        long elapsedNanos = System.nanoTime() - start;
        metrics.record(result.outcome(), elapsedNanos);
        writeLog(request, result, elapsedNanos, technicalCause);
        return result;
    }

    private Result execute(Request request, UUID correlation, long start) throws SQLException {
        return repository.inTransaction(session -> {
            Accounts accounts = new Accounts(null, null);
            Result result;
            try {
                result = executeCore(session, request, correlation);
            } catch (BankingException error) {
                result = handleException(session, request, accounts, error, correlation);
            }
            session.audit(request.hasValidId() ? request.id() : null, correlation,
                    safeOperation(request.operation()), result.outcome().name(), result.reason(), elapsedMs(start));
            return result;
        });
    }

    private Result executeCore(TransactionRepository.Session session, Request request, UUID correlation)
            throws SQLException, BankingException {
        if (!request.hasValidId()) {
            throw new InvalidTransactionException("INVALID_TRANSACTION_ID");
        }

        var entry = session.lockRequest(request);
        LOG.debug("tx_id={} correlation={} phase=canonical_locked status={}", request.id(), correlation, entry.status());
        if (!entry.samePayload()) {
            throw new DuplicateTransactionException(entry.status());
        }
        if (!entry.status().equals("PENDING")) {
            var info = entry.status().equals("SUCCESS") ? null : session.failureInfo(request.id());
            return new Result(
                    REPLAY,
                    entry.status(),
                    info == null ? null : info.errorCategory(),
                    info == null ? null : info.reason(),
                    correlation);
        }

        String validation = request.validationError();
        if (validation != null) {
            Accounts accounts = new Accounts(
                    session.account(request.source(), false),
                    session.account(request.destination(), false));
            return finishRejected(session, request, accounts, new InvalidTransactionException(validation), correlation);
        }

        Accounts accounts = lockAccounts(session, request);
        try {
            checkAccounts(request, accounts);
        } catch (BankingException rejection) {
            return finishRejected(session, request, accounts, rejection, correlation);
        }

        Object savepoint = session.setSavepoint();
        try {
            apply(session, request, accounts);
        } catch (SQLException error) {
            session.rollback(savepoint);
            TechnicalTransactionException failure =
                    new TechnicalTransactionException("BALANCE_WRITE_FAILED", FAILED, error);
            LOG.error("tx_id={} correlation={} phase=balance_write reason=BALANCE_WRITE_FAILED",
                    request.id(), correlation, error);
            session.finish(request.id(), accounts.sourceId(), accounts.destinationId(),
                    request.money(), FAILED.name(), failure.category(), failure.reason());
            return toResult(failure, FAILED.name(), correlation);
        }

        session.finish(request.id(), accounts.sourceId(), accounts.destinationId(),
                request.money(), SUCCESS.name(), null, null);
        return new Result(SUCCESS, SUCCESS.name(), null, null, correlation);
    }

    private Result finishRejected(TransactionRepository.Session session, Request request, Accounts accounts,
                                  BankingException rejection, UUID correlation) throws SQLException {
        session.finish(request.id(), accounts.sourceId(), accounts.destinationId(),
                request.money(), REJECTED.name(), rejection.category(), rejection.reason());
        return toResult(rejection, REJECTED.name(), correlation);
    }

    private Result handleException(TransactionRepository.Session session, Request request, Accounts accounts,
                                   BankingException error, UUID correlation) throws SQLException {
        if (error instanceof DuplicateTransactionException duplicate) {
            return toResult(duplicate, duplicate.canonicalStatus(), correlation);
        }
        if (error.outcome() == REJECTED && !request.hasValidId()) {
            return toResult(error, null, correlation);
        }
        if (error.outcome() == REJECTED || error.outcome() == FAILED) {
            session.finish(request.id(), accounts.sourceId(), accounts.destinationId(),
                    request.money(), error.outcome().name(), error.category(), error.reason());
            return toResult(error, error.outcome().name(), correlation);
        }
        return toResult(error, null, correlation);
    }

    private static Result toResult(BankingException error, String canonicalStatus, UUID correlation) {
        return new Result(error.outcome(), canonicalStatus, error.category(), error.reason(), correlation);
    }

    private Accounts lockAccounts(TransactionRepository.Session session, Request request) throws SQLException {
        if (request.source() == null) return new Accounts(null, session.account(request.destination(), true));
        if (request.destination() == null) return new Accounts(session.account(request.source(), true), null);
        if (request.source().compareTo(request.destination()) < 0) {
            return new Accounts(
                    session.account(request.source(), true),
                    session.account(request.destination(), true));
        }
        Account destination = session.account(request.destination(), true);
        return new Accounts(session.account(request.source(), true), destination);
    }

    private static void checkAccounts(Request request, Accounts accounts) throws BankingException {
        Account source = accounts.source();
        Account destination = accounts.destination();
        if ((request.source() != null && source == null) || (request.destination() != null && destination == null)) {
            throw new AccountNotFoundException();
        }
        if ((source != null && !source.active()) || (destination != null && !destination.active())) {
            throw new InvalidTransactionException(ErrorCategory.BUSINESS_RULE, "INACTIVE_ACCOUNT");
        }
        if (source != null && source.balance().compareTo(request.money()) < 0) {
            throw new InsufficientBalanceException();
        }
    }

    private void apply(TransactionRepository.Session session, Request request, Accounts accounts) throws SQLException {
        if (accounts.source() != null) session.changeBalance(accounts.sourceId(), request.money().negate());
        if (accounts.destination() != null) {
            if (accounts.source() != null) transferProbe.afterDebit(request);
            session.changeBalance(accounts.destinationId(), request.money());
        }
    }

    private static long elapsedMs(long started) {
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

    private static void writeLog(Request request, Result result, long elapsedNanos, Throwable technicalCause) {
        var event = switch (result.outcome()) {
            case SUCCESS, REPLAY -> LOG.atInfo();
            case REJECTED, CONFLICT -> LOG.atWarn();
            case FAILED, UNRESOLVED -> LOG.atError();
        };
        if (technicalCause != null) {
            event = event.setCause(technicalCause);
        }
        event.log("tx_id={} correlation={} source={} destination={} operation={} outcome={} canonical={} duration_ms={} error_category={} reason={}",
                request.hasValidId() ? request.id() : "-",
                result.correlationId(),
                masked(request.source()),
                masked(request.destination()),
                safeOperation(request.operation()),
                result.outcome(),
                result.canonicalStatus(),
                TimeUnit.NANOSECONDS.toMillis(elapsedNanos),
                result.errorCategory(),
                result.reason());
    }
}
