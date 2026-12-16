package dev.bankdemo;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static dev.bankdemo.Result.Outcome.*;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
@Timeout(60)
class BankingPostgresTest {
    private HikariDataSource admin;
    private HikariDataSource pool;
    private String schema;
    private TransactionService service;

    @BeforeEach
    void prepare() throws SQLException {
        Database database = Database.fromEnvironment("BANK_TEST_", null);
        admin = database.open("public", 1, "bank-test-admin");
        schema = Database.createScratchSchema(admin);
        pool = database.open(schema, 10, "bank-test");
        Database.execute(pool, Database.resource("/db/schema.sql"));
        Database.execute(pool, Database.resource("/db/seed.sql"));
        service = new TransactionService(pool);
    }

    @AfterEach
    void clean() throws SQLException {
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
    void onlyOneCompetingWithdrawalSucceedsOnRepeatedRuns() throws Exception {
        for (int run = 0; run < 20; run++) {
            Database.execute(pool, "UPDATE account SET balance = 10000 WHERE account_id = 'ACC-A'");
            var outcomes = race(List.of(
                    request("R7-" + run, "WITHDRAWAL", "ACC-A", null, "7000"),
                    request("R5-" + run, "WITHDRAWAL", "ACC-A", null, "5000")));
            assertEquals(1, outcomes.stream().filter(result -> result.outcome() == SUCCESS).count());
            assertEquals(1, outcomes.stream().filter(result -> result.outcome() == REJECTED).count());
            Result loser = outcomes.get(outcomes.get(0).outcome() == SUCCESS ? 1 : 0);
            assertEquals("INSUFFICIENT_BALANCE", loser.reason());
            assertMoney(outcomes.get(0).outcome() == SUCCESS ? "3000" : "5000", "ACC-A");
        }
        assertEquals("20", read("SELECT count(*) FROM failed_transaction WHERE reason = 'INSUFFICIENT_BALANCE'"));
        assertEquals("40", read("SELECT count(*) FROM transaction_audit"));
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
        assertMoney("10000", "ACC-A");
        assertMoney("2000", "ACC-B");
        assertEquals("FAILED", read("SELECT status FROM bank_transaction WHERE transaction_id = 'BROKEN'"));
        assertEquals("BALANCE_WRITE_FAILED", read("SELECT reason FROM failed_transaction WHERE transaction_id = 'BROKEN'"));
        assertEquals("BALANCE_WRITE_FAILED", read("SELECT error_category FROM failed_transaction WHERE transaction_id = 'BROKEN'"));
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
    void rejectsInvalidRequestsAndKeepsBalances() throws SQLException {
        assertReason("INVALID_AMOUNT", request("ZERO", "DEPOSIT", null, "ACC-A", "0"));
        assertReason("ACCOUNT_NOT_FOUND", request("MISSING", "TRANSFER", "ACC-A", "MISSING", "20"));
        assertReason("INACTIVE_ACCOUNT", request("INACTIVE", "TRANSFER", "ACC-A", "ACC-INACTIVE", "20"));
        assertReason("SAME_ACCOUNT", request("SELF", "TRANSFER", "ACC-A", "ACC-A", "20"));
        assertReason("INVALID_TRANSACTION_ID", request("", "DEPOSIT", null, "ACC-A", "20"));
        assertMoney("10000", "ACC-A");
        assertMoney("500", "ACC-INACTIVE");
        assertEquals("4", read("SELECT count(*) FROM failed_transaction"));
        assertEquals("1", read("SELECT count(*) FROM transaction_audit WHERE transaction_id IS NULL"));
    }

    @Test
    void rejectsConflictingIdAndStoresOriginalPayload() throws SQLException {
        assertEquals(SUCCESS, service.process(request("FIXED", "DEPOSIT", null, "ACC-B", "100")).outcome());
        assertEquals(REPLAY, service.process(request("FIXED", "DEPOSIT", null, "ACC-B", "100.00")).outcome());
        Result conflict = service.process(request("FIXED", "DEPOSIT", null, "ACC-B", "200"));
        assertEquals(CONFLICT, conflict.outcome());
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
        try (var connection = pool.getConnection()) {
            new TransactionStore().reserve(connection, pending);
        }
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
        assertReason("INSUFFICIENT_BALANCE", request("R-REPORT", "WITHDRAWAL", "ACC-A", null, "20000"));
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
    void apiServerProcessesTransactionsBatchesAndReports() throws Exception {
        try (var api = new ApiServer(pool, 0)) {
            api.start();
            String baseUrl = "http://localhost:" + api.port();
            var client = HttpClient.newHttpClient();

            var health = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode());
            assertTrue(health.body().contains("\"database\":\"connected\""));

            var depositBody = Json.stringify(Map.of(
                    "id", "API-DEP-1", "operation", "DEPOSIT", "destination", "ACC-B", "amount", "150.00", "channel", "WEB"));
            var depositResp = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/transactions"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(depositBody)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, depositResp.statusCode());
            assertEquals("SUCCESS", Json.asString(Json.parseObject(depositResp.body()), "outcome"));

            var replayResp = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/transactions"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(depositBody)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, replayResp.statusCode());
            assertEquals("REPLAY", Json.asString(Json.parseObject(replayResp.body()), "outcome"));

            var raceBody = Json.stringify(Map.of(
                    "workers", 2,
                    "requests", List.of(
                            Map.of("id", "API-W7", "operation", "WITHDRAWAL", "source", "ACC-A", "amount", "7000", "channel", "ATM"),
                            Map.of("id", "API-W5", "operation", "WITHDRAWAL", "source", "ACC-A", "amount", "5000", "channel", "ATM"))));
            var raceResp = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/transactions/batch"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(raceBody)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, raceResp.statusCode());
            assertTrue(raceResp.body().contains("\"outcome\":\"SUCCESS\""));
            assertTrue(raceResp.body().contains("\"outcome\":\"REJECTED\""));

            var reportsResp = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/reports?customer=C-DEMO-1&from=2026-01-01&until=2030-01-01&threshold=0"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, reportsResp.statusCode());
            assertTrue(reportsResp.body().contains("top_accounts"));

            var plansResp = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/plans?customer=C-DEMO-1&from=2026-01-01&until=2030-01-01&threshold=0"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, plansResp.statusCode());
            assertTrue(plansResp.body().contains("customer_history"));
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

    private void assertReason(String reason, Request request) {
        Result result = service.process(request);
        assertEquals(REJECTED, result.outcome());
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
