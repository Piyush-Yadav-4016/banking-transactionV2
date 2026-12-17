package dev.bankdemo;

import com.zaxxer.hikari.HikariDataSource;
import dev.bankdemo.model.Request;
import dev.bankdemo.model.Result;
import dev.bankdemo.repository.Database;
import dev.bankdemo.repository.Reports;
import dev.bankdemo.service.TransactionService;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static dev.bankdemo.model.Result.Outcome.*;

final class Benchmark {
    private static final int[] WORKER_COUNTS = {1, 5, 10, 20};
    private static final int ACCOUNT_COUNT = 128;
    private static final int OPENING_BALANCE = 100_000;
    private static final int CONNECTIONS = 20;
    private static final long SEED = 20261122L;

    private Benchmark() {}

    static void run(Database database, int count, Path output) throws Exception {
        Files.createDirectories(output);
        List<Request> workload = workload(count);
        boolean allReconciled = true;
        try (var admin = database.open("public", 2, "bank-benchmark-monitor");
             var csv = new PrintWriter(Files.newBufferedWriter(output.resolve("results.csv"), StandardCharsets.UTF_8))) {
            csv.println("workers,submitted,seconds,tps,committed_tps,success,rejected,failed,replay,conflict,unresolved,"
                    + "balance_mismatches,pending,canonical_count_delta,audit_count_delta,wait_samples,wait_events");
            for (int workers : WORKER_COUNTS) {
                String schema = Database.createScratchSchema(admin);
                String app = "bank-benchmark-" + workers;
                try (var pool = database.open(schema, CONNECTIONS, app)) {
                    seed(pool);
                    allReconciled &= measure(admin, pool, app, workload, workers, csv);
                    if (workers == 20) writePlans(pool, output);
                } finally {
                    Database.dropScratchSchema(admin, schema);
                }
            }
            if (csv.checkError()) throw new IllegalStateException("Could not write benchmark results");
            Files.writeString(output.resolve("environment.txt"), environment(admin, count), StandardCharsets.UTF_8);
        }
        if (!allReconciled) throw new IllegalStateException("Benchmark integrity check failed. See results.csv.");
    }

    private static void seed(HikariDataSource pool) throws SQLException {
        Database.execute(pool, Database.resource("/db/schema.sql"));
        Database.execute(pool, """
                INSERT INTO customer(customer_id, name, contact)
                VALUES ('C-BENCH', 'Synthetic benchmark customer', 'bench@bank.local');
                INSERT INTO account
                SELECT 'A' || lpad(i::text, 3, '0'), 'C-BENCH', %d, true
                FROM generate_series(0,%d) AS i
                """.formatted(OPENING_BALANCE, ACCOUNT_COUNT - 1));
    }

    static List<Request> workload(int count) {
        Random random = new Random(SEED);
        List<Request> requests = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int source = random.nextInt(ACCOUNT_COUNT);
            int destination = (source + 1 + random.nextInt(ACCOUNT_COUNT - 1)) % ACCOUNT_COUNT;
            String amount = Integer.toString(1 + random.nextInt(200));
            String id = "BENCH-" + i;
            Request request;
            if (i % 20 == 19) request = requests.get(i - 1);
            else if (i % 23 == 0) request = new Request(id, "DEPOSIT", null, "MISSING", amount, "WEB");
            else request = switch (i % 3) {
                case 0 -> new Request(id, "DEPOSIT", null, account(destination), amount, "ATM");
                case 1 -> new Request(id, "WITHDRAWAL", account(source), null, amount, "BRANCH");
                default -> new Request(id, "TRANSFER", account(source), account(destination), amount, "MOBILE");
            };
            requests.add(request);
        }
        return requests;
    }

    private static String account(int index) {
        return String.format(Locale.ROOT, "A%03d", index);
    }

    private static boolean measure(HikariDataSource admin, HikariDataSource pool, String app, List<Request> requests,
                                   int workers, PrintWriter csv) throws Exception {
        var results = new EnumMap<Result.Outcome, Integer>(Result.Outcome.class);
        var waits = new ConcurrentHashMap<String, Long>();
        var monitor = Executors.newSingleThreadScheduledExecutor();
        monitor.scheduleWithFixedDelay(() -> sampleWaits(admin, app, waits), 0, 250, TimeUnit.MILLISECONDS);
        long started = System.nanoTime();
        double seconds;
        try {
            Batch.run(new TransactionService(pool), requests, workers,
                    result -> results.merge(result.outcome(), 1, Integer::sum));
            seconds = (System.nanoTime() - started) / 1_000_000_000d;
        } finally {
            monitor.shutdownNow();
            if (!monitor.awaitTermination(10, TimeUnit.SECONDS)) throw new IllegalStateException("Monitor did not stop");
        }
        int submitted = requests.size();
        int completed = results.values().stream().mapToInt(Integer::intValue).sum();
        int success = results.getOrDefault(SUCCESS, 0);
        int rejected = results.getOrDefault(REJECTED, 0);
        int failed = results.getOrDefault(FAILED, 0);
        int replay = results.getOrDefault(REPLAY, 0);
        int conflict = results.getOrDefault(CONFLICT, 0);
        int unresolved = results.getOrDefault(UNRESOLVED, 0);
        int mismatches = balanceMismatches(pool);
        int pending = scalar(pool, "SELECT count(*) FROM bank_transaction WHERE status = 'PENDING'");
        int canonicalDelta = scalar(pool, "SELECT count(*) FROM bank_transaction") - success - rejected - failed;
        int auditDelta = scalar(pool, "SELECT count(*) FROM transaction_audit") - submitted;
        long expectedRejected = requests.stream().filter(request -> "MISSING".equals(request.destination()))
                .map(Request::id).distinct().count();
        csv.printf(Locale.ROOT, "%d,%d,%.6f,%.3f,%.3f,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,\"%s\"%n",
                workers, submitted, seconds, (completed - unresolved) / seconds, success / seconds,
                success, rejected, failed, replay, conflict, unresolved, mismatches, pending, canonicalDelta,
                auditDelta, waits.getOrDefault("samples", 0L), new TreeMap<>(waits));
        csv.flush();
        System.out.printf(Locale.ROOT, "workers=%d requests=%d seconds=%.3f tps=%.1f mismatches=%d%n",
                workers, submitted, seconds, (completed - unresolved) / seconds, mismatches);
        return completed == submitted && unresolved == 0 && mismatches == 0 && pending == 0
                && canonicalDelta == 0 && auditDelta == 0 && failed == 0 && conflict == 0
                && replay == submitted / 20 && rejected == expectedRejected;
    }

    private static void sampleWaits(HikariDataSource admin, String app, Map<String, Long> counts) {
        try (var connection = admin.getConnection(); var statement = connection.prepareStatement("""
                SELECT wait_event_type, wait_event, count(*) FROM pg_stat_activity
                WHERE application_name = ? AND state = 'active' AND wait_event IS NOT NULL
                GROUP BY wait_event_type, wait_event
                """)) {
            statement.setQueryTimeout(3);
            statement.setString(1, app);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    String event = rows.getString(1) + ":" + rows.getString(2);
                    counts.merge(event, rows.getLong(3), Long::sum);
                }
                counts.merge("samples", 1L, Long::sum);
            }
        } catch (SQLException error) {
            counts.merge("sample_errors", 1L, Long::sum);
        }
    }

    private static int balanceMismatches(HikariDataSource pool) throws SQLException {
        return scalar(pool, """
                WITH deltas AS (
                    SELECT source_account_id AS account_id, -amount AS delta FROM bank_transaction
                    WHERE status = 'SUCCESS' AND source_account_id IS NOT NULL
                    UNION ALL
                    SELECT destination_account_id, amount FROM bank_transaction
                    WHERE status = 'SUCCESS' AND destination_account_id IS NOT NULL
                ), totals AS (
                    SELECT account_id, sum(delta) AS delta FROM deltas GROUP BY account_id
                )
                SELECT count(*) FROM account a LEFT JOIN totals t USING (account_id)
                WHERE a.balance < 0 OR a.balance <> %d + coalesce(t.delta, 0)
                """.formatted(OPENING_BALANCE));
    }

    private static int scalar(HikariDataSource pool, String sql) throws SQLException {
        try (var connection = pool.getConnection(); var statement = connection.createStatement();
             var rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private static void writePlans(HikariDataSource pool, Path output) throws Exception {
        Database.execute(pool, "ANALYZE account; ANALYZE bank_transaction; ANALYZE failed_transaction;");
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        try (var writer = new PrintWriter(Files.newBufferedWriter(output.resolve("query-plans.txt"), StandardCharsets.UTF_8))) {
            new Reports().write(pool, writer, "C-BENCH", today.minusDays(1), today.plusDays(2), 10, true);
        }
    }

    private static String environment(HikariDataSource pool, int count) throws SQLException {
        String postgres;
        try (var connection = pool.getConnection()) {
            postgres = connection.getMetaData().getDatabaseProductVersion();
        }
        return """
                java=%s
                postgres=%s
                os=%s %s
                visible_processors=%d
                seed=%d
                submitted_per_run=%d
                account_count=%d
                opening_balance=%d
                connection_pool_limit=%d
                log_level=%s
                wait_sample_interval_ms=250 plus sampling time
                """.formatted(System.getProperty("java.version"), postgres, System.getProperty("os.name"),
                System.getProperty("os.arch"), Runtime.getRuntime().availableProcessors(), SEED, count,
                ACCOUNT_COUNT, OPENING_BALANCE, CONNECTIONS, EnvConfig.load().getOrDefault("BANK_LOG_LEVEL", "INFO"));
    }
}
