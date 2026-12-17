package dev.bankdemo;

import dev.bankdemo.model.Account;
import dev.bankdemo.model.ErrorCategory;
import dev.bankdemo.model.Request;
import dev.bankdemo.model.Result;
import dev.bankdemo.repository.TransactionRepository;
import dev.bankdemo.service.TransactionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static dev.bankdemo.model.Result.Outcome.*;
import static org.junit.jupiter.api.Assertions.*;

/** Fast unit tests of TransactionService business rules, error categories, and metrics using an in-memory repository. */
class TransactionServiceUnitTest {
    private FakeRepository repo;
    private TransactionService service;

    @BeforeEach
    void setUp() {
        repo = new FakeRepository();
        repo.accounts.put("ACC-A", new Account("ACC-A", "C1", "Alice", null, new BigDecimal("1000.00"), true));
        repo.accounts.put("ACC-B", new Account("ACC-B", "C2", "Bob", null, new BigDecimal("500.00"), true));
        repo.accounts.put("ACC-OFF", new Account("ACC-OFF", "C1", "Alice", null, new BigDecimal("250.00"), false));
        service = new TransactionService(repo);
    }

    @Test
    void processesDepositWithdrawalTransferAndRecordsMicrometerMetrics() {
        assertEquals(SUCCESS, service.process(new Request("U-1", "DEPOSIT", null, "ACC-A", "200.00", "WEB")).outcome());
        assertEquals(SUCCESS, service.process(new Request("U-2", "WITHDRAWAL", "ACC-A", null, "150.00", "ATM")).outcome());
        assertEquals(SUCCESS, service.process(new Request("U-3", "TRANSFER", "ACC-A", "ACC-B", "300.00", "MOBILE")).outcome());

        assertEquals(0, new BigDecimal("750.00").compareTo(repo.accounts.get("ACC-A").balance()));
        assertEquals(0, new BigDecimal("800.00").compareTo(repo.accounts.get("ACC-B").balance()));

        var metrics = service.metrics().snapshot();
        assertEquals(3L, metrics.get("success"));
        assertEquals(3L, metrics.get("totalTimed"));
    }

    @Test
    void classifiesValidationBusinessRuleAndIdempotencyCategories() {
        Result invalidAmt = service.process(new Request("U-AMT", "DEPOSIT", null, "ACC-A", "-10", "WEB"));
        assertEquals(REJECTED, invalidAmt.outcome());
        assertEquals(ErrorCategory.VALIDATION, invalidAmt.errorCategory());
        assertEquals("INVALID_AMOUNT", invalidAmt.reason());

        Result missingAcc = service.process(new Request("U-MISS", "WITHDRAWAL", "NOPE", null, "10", "ATM"));
        assertEquals(REJECTED, missingAcc.outcome());
        assertEquals(ErrorCategory.VALIDATION, missingAcc.errorCategory());
        assertEquals("ACCOUNT_NOT_FOUND", missingAcc.reason());

        Result inactiveWithdrawal = service.process(new Request("U-INACT-W", "WITHDRAWAL", "ACC-OFF", null, "10", "ATM"));
        assertEquals(REJECTED, inactiveWithdrawal.outcome());
        assertEquals(ErrorCategory.BUSINESS_RULE, inactiveWithdrawal.errorCategory());
        assertEquals("INACTIVE_ACCOUNT", inactiveWithdrawal.reason());

        Result insufficientTransfer = service.process(new Request("U-INSUFF-T", "TRANSFER", "ACC-B", "ACC-A", "900", "WEB"));
        assertEquals(REJECTED, insufficientTransfer.outcome());
        assertEquals(ErrorCategory.BUSINESS_RULE, insufficientTransfer.errorCategory());
        assertEquals("INSUFFICIENT_BALANCE", insufficientTransfer.reason());

        assertEquals(SUCCESS, service.process(new Request("U-DUP", "DEPOSIT", null, "ACC-A", "50", "WEB")).outcome());
        Result replay = service.process(new Request("U-DUP", "DEPOSIT", null, "ACC-A", "50.00", "WEB"));
        assertEquals(REPLAY, replay.outcome());

        Result conflict = service.process(new Request("U-DUP", "DEPOSIT", null, "ACC-A", "75", "WEB"));
        assertEquals(CONFLICT, conflict.outcome());
        assertEquals(ErrorCategory.IDEMPOTENCY, conflict.errorCategory());
        assertEquals("DUPLICATE_ID_CONFLICT", conflict.reason());
    }

    @Test
    void rollsBackToSavepointOnTechnicalBalanceWriteFailure() {
        TransactionService failing = new TransactionService(repo, req -> {
            throw new SQLException("Simulated credit failure", "XX000");
        }, service.metrics());
        Result failed = failing.process(new Request("U-FAIL", "TRANSFER", "ACC-A", "ACC-B", "100", "WEB"));
        assertEquals(FAILED, failed.outcome());
        assertEquals(ErrorCategory.TECHNICAL, failed.errorCategory());
        assertEquals("BALANCE_WRITE_FAILED", failed.reason());
        assertEquals(0, new BigDecimal("1000.00").compareTo(repo.accounts.get("ACC-A").balance()));
        assertEquals(0, new BigDecimal("500.00").compareTo(repo.accounts.get("ACC-B").balance()));
    }

    private static final class FakeRepository implements TransactionRepository {
        final Map<String, Account> accounts = new HashMap<>();
        final Map<String, TxRow> transactions = new HashMap<>();

        static class TxRow {
            Request request;
            String status = "PENDING";
            ErrorCategory errorCategory;
            String reason;
        }

        @Override
        public void reserve(Request request) {
            transactions.computeIfAbsent(request.id(), id -> {
                TxRow row = new TxRow();
                row.request = request;
                return row;
            });
        }

        @Override
        public <T> T inTransaction(TransactionWork<T> work) throws SQLException {
            Map<String, BigDecimal> snapshot = new HashMap<>();
            accounts.forEach((k, v) -> snapshot.put(k, v.balance()));
            return work.execute(new Session() {
                @Override
                public Entry lockRequest(Request request) {
                    TxRow row = transactions.get(request.id());
                    boolean same = row.request.operation().equals(request.operation())
                            && Objects.equals(row.request.source(), request.source())
                            && Objects.equals(row.request.destination(), request.destination())
                            && row.request.amount().equals(request.amount())
                            && row.request.channel().equals(request.channel());
                    return new Entry(row.status, same);
                }

                @Override
                public FailureInfo failureInfo(String transactionId) {
                    TxRow row = transactions.get(transactionId);
                    return row == null ? null : new FailureInfo(row.errorCategory, row.reason);
                }

                @Override
                public Account account(String id, boolean lock) {
                    return id == null ? null : accounts.get(id);
                }

                @Override
                public void changeBalance(String accountId, BigDecimal delta) {
                    Account current = accounts.get(accountId);
                    accounts.put(accountId, new Account(current.id(), current.customerId(),
                            current.customerName(), current.customerContact(),
                            current.balance().add(delta), current.active()));
                }

                @Override
                public Object setSavepoint() {
                    Map<String, BigDecimal> sp = new HashMap<>();
                    accounts.forEach((k, v) -> sp.put(k, v.balance()));
                    return sp;
                }

                @Override
                @SuppressWarnings("unchecked")
                public void rollback(Object savepoint) {
                    Map<String, BigDecimal> sp = (Map<String, BigDecimal>) savepoint;
                    sp.forEach((k, bal) -> {
                        Account current = accounts.get(k);
                        accounts.put(k, new Account(current.id(), current.customerId(),
                                current.customerName(), current.customerContact(), bal, current.active()));
                    });
                }

                @Override
                public void finish(String id, String sourceId, String destinationId, BigDecimal amount,
                                   String status, ErrorCategory errorCategory, String reason) {
                    TxRow row = transactions.get(id);
                    row.status = status;
                    row.errorCategory = errorCategory;
                    row.reason = reason;
                }

                @Override
                public void audit(String id, UUID correlationId, String operation,
                                  String outcome, String reason, long elapsedMs) {
                }
            });
        }
    }
}
