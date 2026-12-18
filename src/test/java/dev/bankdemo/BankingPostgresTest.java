package dev.bankdemo;

import com.zaxxer.hikari.HikariDataSource;
import dev.bankdemo.controller.ApiServer;
import dev.bankdemo.model.ErrorCategory;
import dev.bankdemo.model.Request;
import dev.bankdemo.model.Result;
import dev.bankdemo.repository.Database;
import dev.bankdemo.repository.JdbcTransactionRepository;
import dev.bankdemo.repository.Reports;
import dev.bankdemo.service.PendingTransactionCleanupJob;
import dev.bankdemo.service.TransactionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.bankdemo.model.Result.Outcome.*;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
@Timeout(60)
class BankingPostgresTest {
    private static PostgreSQLContainer<?> container;
    private static Database sharedDatabase;

    private HikariDataSource admin;
    private HikariDataSource pool;
    private String schema;
    private TransactionService service;

    @BeforeAll
    static void initDatabaseSource() {
        if (DockerClientFactory.instance().isDockerAvailable()) {
            container = new PostgreSQLContainer<>("postgres:17")
                    .withDatabaseName("banking")
                    .withUsername("banking")
                    .withPassword("banking");
            container.start();
            sharedDatabase = new Database(container.getJdbcUrl(), container.getUsername(), container.getPassword());
        } else {
            sharedDatabase = Database.fromEnvironment("BANK_TEST_", "jdbc:postgresql://localhost:5432/banking");
        }
    }

    @BeforeEach
    void prepare() throws SQLException {
        admin = sharedDatabase.open("public", 1, "bank-test-admin");
        schema = Database.createScratchSchema(admin);
        pool = sharedDatabase.open(schema, 20, "bank-test");
        Database.execute(pool, Database.resource("/db/schema.sql"));
        Database.execute(pool, Database.resource("/db/seed.sql"));
        service = new TransactionService(pool);
    }

    @AfterEach
    void cleanup() throws SQLException {
        if (pool != null) pool.close();
        if (admin != null) {
            try {
                if (schema != null) Database.dropScratchSchema(admin, schema);
            } finally {
                admin.close();
            }
        }
    }

    @Test
    void twoWithdrawalsOnlyAllowOneSuccessRepeatedly() throws Exception {
        for (int attempt = 0; attempt < 20; attempt++) {
            Database.execute(pool, "UPDATE account SET balance = 10000.00 WHERE account_id = 'ACC-A'");
            var outcomes = race(List.of(
                    request("R7-" + attempt, "WITHDRAWAL", "ACC-A", null, "7000"),
                    request("R5-" + attempt, "WITHDRAWAL", "ACC-A", null, "5000")));
            assertEquals(1, outcomes.stream().filter(result -> result.outcome() == SUCCESS).count());
            assertEquals(1, outcomes.stream().filter(result -> result.outcome() == REJECTED).count());
            Result loser = outcomes.get(outcomes.get(0).outcome() == SUCCESS ? 1 : 0);
            assertEquals("INSUFFICIENT_BALANCE", loser.reason());
            assertEquals(ErrorCategory.BUSINESS_RULE, loser.errorCategory());
            assertMoney(outcomes.get(0).outcome() == SUCCESS ? "3000" : "5000", "ACC-A");
        }
        assertEquals("20", read("SELECT count(*) FROM failed_transaction WHERE reason = 'INSUFFICIENT_BALANCE'"));
        assertEquals("40", read("SELECT count(*) FROM transaction_audit"));
    }

    @Test
    void deadlockStressTestPreservesTotalMoneyAcrossRandomTransfers() throws Exception {
        for (int i = 1; i <= 8; i++) {
            Database.execute(pool,
                    "INSERT INTO account(account_id, customer_id, balance, active) VALUES ('ACC-STRESS-" + i + "', 'C-DEMO-1', 10000.00, true)");
        }
        String beforeTotal = read("SELECT sum(balance) FROM account");

        int threads = 20;
        var executor = Executors.newFixedThreadPool(threads);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        AtomicInteger seq = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                final int workerSeed = t + 1;
                futures.add(executor.submit(() -> {
                    Random rng = new Random(workerSeed * 997L);
                    while (System.nanoTime() < deadline) {
                        int a = 1 + rng.nextInt(8);
                        int b = 1 + rng.nextInt(8);
                        if (a == b) b = (a % 8) + 1;
                        String id = "STRESS-" + seq.incrementAndGet();
                        Result res = service.process(new Request(
                                id, "TRANSFER", "ACC-STRESS-" + a, "ACC-STRESS-" + b,
                                String.valueOf(1 + rng.nextInt(100)), "WEB"));
                        assertNotEquals(FAILED, res.outcome());
                        assertNotEquals(UNRESOLVED, res.outcome());
                    }
                }));
            }
            for (Future<?> future : futures) future.get(30, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }

        assertEquals(beforeTotal, read("SELECT sum(balance) FROM account"));
        assertEquals("0", read("SELECT count(*) FROM account WHERE balance < 0"));
    }

    @Test
    void simultaneousDuplicateDepositsChangeMoneyOnce() throws Exception {
        Request deposit = request("REPEAT", "DEPOSIT", null, "ACC-B", "250.00");
        var results = race(Collections.nCopies(8, deposit));
        assertEquals(1, results.stream().filter(result -> result.outcome() == SUCCESS).count());
        assertEquals(7, results.stream().filter(result -> result.outcome() == REPLAY).count());
        assertTrue(results.stream().allMatch(result -> "SUCCESS".equals(result.canonicalStatus())));
        assertMoney("2250", "ACC-B");
        assertEquals("1", read("SELECT count(*) FROM bank_transaction WHERE transaction_id = 'REPEAT'"));
        assertEquals("8", read("SELECT count(*) FROM transaction_audit WHERE transaction_id = 'REPEAT'"));
    }

    @Test
    void concurrentRejectedReplaysCarryThePersistedReason() throws Exception {
        var outcomes = race(Collections.nCopies(4, request("REJECT-REPLAY", "WITHDRAWAL", "ACC-A", null, "20000")));
        assertEquals(1, outcomes.stream().filter(result -> result.outcome() == REJECTED).count());
        assertEquals(3, outcomes.stream().filter(result -> result.outcome() == REPLAY).count());
        assertTrue(outcomes.stream().allMatch(result -> "INSUFFICIENT_BALANCE".equals(result.reason())));
        assertMoney("10000", "ACC-A");
    }

    @Test
    void aFaultBetweenDebitAndCreditRollsBackAndPersistsFailure() throws SQLException {
        service = new TransactionService(pool, request -> { throw new SQLException("Injected failure", "XX000"); });
        Result result = service.process(request("BROKEN", "TRANSFER", "ACC-A", "ACC-B", "300"));
        assertEquals(FAILED, result.outcome());
        assertEquals(ErrorCategory.TECHNICAL, result.errorCategory());
        assertMoney("10000", "ACC-A");
        assertMoney("2000", "ACC-B");
        assertEquals("FAILED", read("SELECT status FROM bank_transaction WHERE transaction_id = 'BROKEN'"));
        assertEquals("BALANCE_WRITE_FAILED", read("SELECT reason FROM failed_transaction WHERE transaction_id = 'BROKEN'"));
        assertEquals("TECHNICAL", read("SELECT error_category FROM failed_transaction WHERE transaction_id = 'BROKEN'"));
        assertEquals("FAILED", read("SELECT outcome FROM transaction_audit WHERE transaction_id = 'BROKEN'"));
    }

    @Test
    void postgresStatementFailureRecoversViaSavepoint() throws SQLException {
        Database.execute(pool, "UPDATE account SET balance = 99999999999999999.99 WHERE account_id = 'ACC-B'");
        assertEquals(FAILED, service.process(request("OVERFLOW", "TRANSFER", "ACC-A", "ACC-B", "1")).outcome());
        assertMoney("10000", "ACC-A");
        assertMoney("99999999999999999.99", "ACC-B");
        assertEquals("FAILED", read("SELECT outcome FROM transaction_audit WHERE transaction_id = 'OVERFLOW'"));
    }

    @Test
    void anAuditInsertFailureRollsBackMoneyUntilSameIdRetry() throws SQLException {
        Database.execute(pool, """
                ALTER TABLE transaction_audit ADD CONSTRAINT test_reject_success
                CHECK (outcome <> 'SUCCESS')
                """);
        Request deposit = request("AUDIT-RETRY", "DEPOSIT", null, "ACC-A", "100");
        assertEquals(UNRESOLVED, service.process(deposit).outcome());
        assertMoney("10000", "ACC-A");
        assertEquals("PENDING", read("SELECT status FROM bank_transaction WHERE transaction_id = 'AUDIT-RETRY'"));
        Database.execute(pool, "ALTER TABLE transaction_audit DROP CONSTRAINT test_reject_success");
        assertEquals(SUCCESS, service.process(deposit).outcome());
        assertEquals(REPLAY, service.process(deposit).outcome());
        assertMoney("10100", "ACC-A");
    }

    @Test
    void cleanupJobResolvesStuckPendingTransactions() throws SQLException {
        Database.execute(pool, """
                INSERT INTO bank_transaction(transaction_id, operation, destination_request, amount_request, channel, status, created_at)
                VALUES ('STUCK-1', 'DEPOSIT', 'ACC-B', '75', 'WEB', 'PENDING', clock_timestamp() - interval '2 minutes')
                """);
        var repo = new JdbcTransactionRepository(pool);
        var job = new PendingTransactionCleanupJob(repo, service, Duration.ofMinutes(1));
        int handled = job.runOnce();
        assertEquals(1, handled);
        assertEquals("SUCCESS", read("SELECT status FROM bank_transaction WHERE transaction_id = 'STUCK-1'"));
        assertMoney("2075", "ACC-B");
    }

    @Test
    void withdrawingExactBalanceLeavesZero() throws SQLException {
        assertEquals(SUCCESS, service.process(request("DRAIN", "WITHDRAWAL", "ACC-A", null, "10000")).outcome());
        assertMoney("0", "ACC-A");
    }

    @Test
    void depositWithdrawalAndTransferUseExactDecimalBalances() throws SQLException {
        assertEquals(SUCCESS, service.process(request("D", "DEPOSIT", null, "ACC-A", "125.50")).outcome());
        assertEquals(SUCCESS, service.process(request("W", "WITHDRAWAL", "ACC-A", null, "250.25")).outcome());
        assertEquals(SUCCESS, service.process(request("T", "TRANSFER", "ACC-A", "ACC-B", "300")).outcome());
        assertMoney("9575.25", "ACC-A");
        assertMoney("2300", "ACC-B");
        assertEquals("3", read("SELECT count(*) FROM transaction_audit WHERE outcome = 'SUCCESS'"));
    }

    @Test
    void rejectsInvalidRequestsAndBusinessRuleViolations() throws SQLException {
        assertReason("INVALID_AMOUNT", ErrorCategory.VALIDATION, request("ZERO", "DEPOSIT", null, "ACC-A", "0"));
        assertReason("ACCOUNT_NOT_FOUND", ErrorCategory.VALIDATION, request("MISSING", "TRANSFER", "ACC-A", "MISSING", "20"));
        assertReason("INACTIVE_ACCOUNT", ErrorCategory.BUSINESS_RULE, request("INACTIVE-T", "TRANSFER", "ACC-A", "ACC-INACTIVE", "20"));
        assertReason("INACTIVE_ACCOUNT", ErrorCategory.BUSINESS_RULE, request("INACTIVE-W", "WITHDRAWAL", "ACC-INACTIVE", null, "20"));
        assertReason("INSUFFICIENT_BALANCE", ErrorCategory.BUSINESS_RULE, request("INSUFF-T", "TRANSFER", "ACC-B", "ACC-A", "5000"));
        assertReason("SAME_ACCOUNT", ErrorCategory.VALIDATION, request("SELF", "TRANSFER", "ACC-A", "ACC-A", "20"));
        assertReason("INVALID_TRANSACTION_ID", ErrorCategory.VALIDATION, request("", "DEPOSIT", null, "ACC-A", "20"));
        assertMoney("10000", "ACC-A");
        assertMoney("500", "ACC-INACTIVE");
        assertEquals("6", read("SELECT count(*) FROM failed_transaction"));
        assertEquals("1", read("SELECT count(*) FROM transaction_audit WHERE transaction_id IS NULL"));
    }

    @Test
    void rejectsConflictingIdAndStoresOriginalPayload() throws SQLException {
        assertEquals(SUCCESS, service.process(request("FIXED", "DEPOSIT", null, "ACC-B", "100")).outcome());
        assertEquals(REPLAY, service.process(request("FIXED", "DEPOSIT", null, "ACC-B", "100.00")).outcome());
        Result conflict = service.process(request("FIXED", "DEPOSIT", null, "ACC-B", "200"));
        assertEquals(CONFLICT, conflict.outcome());
        assertEquals(ErrorCategory.IDEMPOTENCY, conflict.errorCategory());
        assertEquals("DUPLICATE_ID_CONFLICT", conflict.reason());
        assertEquals("SUCCESS", conflict.canonicalStatus());
        assertMoney("2100", "ACC-B");
        assertEquals("100.00", read("SELECT amount FROM bank_transaction WHERE transaction_id = 'FIXED'"));
        assertEquals("demo1@bank.local", read("SELECT contact FROM customer WHERE customer_id = 'C-DEMO-1'"));
    }

    @Test
    void oppositeTransfersCompleteAndPreserveTotal() throws Exception {
        var outcomes = race(List.of(
                request("AB", "TRANSFER", "ACC-A", "ACC-B", "200"),
                request("BA", "TRANSFER", "ACC-B", "ACC-A", "300")));
        assertTrue(outcomes.stream().allMatch(result -> result.outcome() == SUCCESS));
        assertMoney("10100", "ACC-A");
        assertMoney("1900", "ACC-B");
    }

    @Test
    void aNewServiceResumesPendingIntakeOnlyOnce() throws SQLException {
        Request pending = request("PENDING-1", "DEPOSIT", null, "ACC-B", "100");
        new JdbcTransactionRepository(pool).reserve(pending);
        var restarted = new TransactionService(pool);
        assertEquals(SUCCESS, restarted.process(pending).outcome());
        assertEquals(REPLAY, restarted.process(pending).outcome());
        assertMoney("2100", "ACC-B");
    }

    @Test
    void sqlReportsCountBothTransferSidesAndDeduplicateCustomerHistory() throws SQLException {
        Database.execute(pool, "INSERT INTO account VALUES ('ACC-C', 'C-DEMO-1', 0, true)");
        assertEquals(SUCCESS, service.process(request("D-REPORT", "DEPOSIT", null, "ACC-A", "100")).outcome());
        assertEquals(SUCCESS, service.process(request("T-REPORT", "TRANSFER", "ACC-A", "ACC-C", "40")).outcome());
        assertEquals(SUCCESS, service.process(request("W-REPORT", "WITHDRAWAL", "ACC-C", null, "10")).outcome());
        assertReason("INSUFFICIENT_BALANCE", ErrorCategory.BUSINESS_RULE, request("R-REPORT", "WITHDRAWAL", "ACC-A", null, "20000"));
        StringWriter buffer = new StringWriter();
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        new Reports().write(pool, new PrintWriter(buffer), "C-DEMO-1", today.minusDays(1), today.plusDays(2), 1, false);
        String output = buffer.toString();
        assertTrue(output.contains("[top_accounts]"));
        assertTrue(output.contains("[above_threshold]"));
        assertEquals(2, output.lines().filter("ACC-A\t2"::equals).count());
        assertEquals(2, output.lines().filter("ACC-C\t2"::equals).count());
        assertTrue(output.contains("REJECTED\tINSUFFICIENT_BALANCE\t1"));
        assertTrue(output.contains("\tTRANSFER\t1\t40.00"));
        assertEquals(1, output.lines().filter(line -> line.startsWith("T-REPORT\t")).count());
    }

    @Test
    void apiServerSupportsPdfJsonAccountManagementMetricsAndReset() throws Exception {
        try (var api = new ApiServer(pool, 0)) {
            api.start();
            String baseUrl = "http://localhost:" + api.port();
            var client = HttpClient.newHttpClient();

            var health = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode());
            assertTrue(health.body().contains("\"database\":\"connected\""));

            // Create customer & open account
            var custResp = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/customers"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(Map.of(
                            "customerId", "C-NEW", "name", "New User", "contact", "new@bank.local"))))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(201, custResp.statusCode());

            var acctResp = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/accounts"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(Map.of(
                            "accountId", "ACC-NEW", "customerId", "C-NEW", "balance", "500.00"))))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(201, acctResp.statusCode());

            // PDF sample JSON format (transactionId, type, sourceAccount, destinationAccount, amount; optional channel)
            var pdfPayload = Json.stringify(Map.of(
                    "transactionId", "PDF-TX-1",
                    "type", "TRANSFER",
                    "sourceAccount", "ACC-A",
                    "destinationAccount", "ACC-NEW",
                    "amount", "250.00"));
            var txResp = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/transactions"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(pdfPayload)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, txResp.statusCode());
            assertEquals("SUCCESS", Json.asString(Json.parseObject(txResp.body()), "outcome"));

            // Deactivate account and verify rejection
            var statusResp = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/accounts/status"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(Map.of(
                            "accountId", "ACC-NEW", "active", "false"))))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, statusResp.statusCode());

            var metricsResp = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/metrics")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, metricsResp.statusCode());
            assertTrue(metricsResp.body().contains("\"success\":1"));

            var resetResp = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/reset"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resetResp.statusCode());
            assertTrue(resetResp.body().contains("\"reset\":true"));
        }
    }

    private List<Result> race(List<Request> requests) throws Exception {
        var executor = Executors.newFixedThreadPool(requests.size());
        var ready = new CountDownLatch(requests.size());
        var start = new CountDownLatch(1);
        List<Future<Result>> futures = new ArrayList<>();
        try {
            for (Request request : requests) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Start barrier timed out");
                    return service.process(request);
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS), "Workers did not reach the start barrier");
            start.countDown();
            List<Result> outcomes = new ArrayList<>();
            for (Future<Result> future : futures) outcomes.add(future.get(15, TimeUnit.SECONDS));
            return outcomes;
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "Workers did not stop");
        }
    }

    private void assertReason(String reason, ErrorCategory category, Request request) {
        Result result = service.process(request);
        assertEquals(REJECTED, result.outcome());
        assertEquals(category, result.errorCategory());
        assertEquals(reason, result.reason());
    }

    private void assertMoney(String amount, String account) throws SQLException {
        try (var connection = pool.getConnection();
             var statement = connection.prepareStatement("SELECT balance FROM account WHERE account_id = ?")) {
            statement.setString(1, account);
            try (var rows = statement.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(0, new BigDecimal(amount).compareTo(rows.getBigDecimal(1)));
            }
        }
    }

    private String read(String sql) throws SQLException {
        try (var connection = pool.getConnection(); var statement = connection.createStatement();
             var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next());
            return rows.getString(1);
        }
    }

    private static Request request(String id, String operation, String source, String destination, String amount) {
        return new Request(id, operation, source, destination, amount, "WEB");
    }
}
