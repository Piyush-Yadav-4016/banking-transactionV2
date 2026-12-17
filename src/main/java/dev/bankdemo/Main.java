package dev.bankdemo;

import com.zaxxer.hikari.HikariDataSource;
import dev.bankdemo.controller.ApiServer;
import dev.bankdemo.model.Request;
import dev.bankdemo.model.Result;
import dev.bankdemo.repository.Database;
import dev.bankdemo.repository.Reports;
import dev.bankdemo.service.TransactionService;

import java.io.PrintWriter;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CountDownLatch;

public final class Main {
    private Main() {}

    public static void main(String[] args) throws Exception {
        EnvConfig config = EnvConfig.load();
        config.applyLogLevel();
        if (args.length == 0 || args[0].equals("help")) {
            usage();
            return;
        }
        Database db = Database.fromConfig(config, "BANK_DB_", "jdbc:postgresql://localhost:5432/banking");
        switch (args[0]) {
            case "benchmark" -> {
                if (args.length > 3) throw new IllegalArgumentException("Expected benchmark [request-count] [output-dir]");
                int count = args.length > 1 ? Integer.parseInt(args[1]) : 50_000;
                if (count < 50_000) throw new IllegalArgumentException("Benchmark requires at least 50,000 requests per run");
                Benchmark.run(db, count, Path.of(args.length > 2 ? args[2] : "benchmark-results"));
            }
            case "demo" -> demo(db);
            case "server" -> {
                if (args.length > 2) throw new IllegalArgumentException("Expected server [port]");
                int port = args.length == 2
                        ? Integer.parseInt(args[1])
                        : config.getInt("BANK_API_PORT", 8080);
                if (port < 1 || port > 65535) throw new IllegalArgumentException("Port must be between 1 and 65535");
                serve(db, port);
            }
            case "init", "submit", "reports", "plans" -> {
                try (var pool = db.open("public", 4, "bank-cli")) {
                    switch (args[0]) {
                        case "init" -> Database.initialize(pool);
                        case "submit" -> {
                            if (args.length != 7) throw new IllegalArgumentException("Expected six transaction arguments");
                            Request request = new Request(args[1], args[2], reference(args[3]), reference(args[4]), args[5], args[6]);
                            Result result = new TransactionService(pool).process(request);
                            System.out.println(result);
                            if (result.outcome() == Result.Outcome.UNRESOLVED) {
                                throw new IllegalStateException("Outcome unresolved. Retry using the same transaction ID.");
                            }
                        }
                        default -> report(pool, args);
                    }
                }
            }
            default -> throw new IllegalArgumentException("Unknown command: " + args[0] + ". Run help.");
        }
    }

    private static String reference(String value) {
        return "-".equals(value) ? null : value;
    }

    private static void serve(Database db, int port) throws Exception {
        try (var pool = db.open("public", 20, "bank-api")) {
            Database.initialize(pool);
            try (var api = new ApiServer(pool, port)) {
                var stopped = new CountDownLatch(1);
                Runtime.getRuntime().addShutdownHook(new Thread(stopped::countDown, "bank-api-shutdown"));
                api.start();
                System.out.println("Banking API listening on http://localhost:" + api.port());
                stopped.await();
            }
        }
    }

    private static void demo(Database db) throws Exception {
        try (var admin = db.open("public", 1, "bank-demo-admin")) {
            String schema = Database.createScratchSchema(admin);
            try (var pool = db.open(schema, 4, "bank-demo")) {
                Database.initialize(pool);
                var service = new TransactionService(pool);
                var deposit = new Request("DEMO-DEP", "DEPOSIT", null, "ACC-B", "100", "MOBILE");
                print(deposit.id(), service.process(deposit));
                print(deposit.id(), service.process(deposit));
                var withdrawals = List.of(
                        new Request("DEMO-7000", "WITHDRAWAL", "ACC-A", null, "7000", "ATM"),
                        new Request("DEMO-5000", "WITHDRAWAL", "ACC-A", null, "5000", "ATM"));
                Batch.run(service, withdrawals, 2, System.out::println);
                var transfer = new Request("DEMO-TRANSFER", "TRANSFER", "ACC-B", "ACC-A", "50", "WEB");
                print(transfer.id(), service.process(transfer));
                try (var connection = pool.getConnection(); var statement = connection.createStatement();
                     var rows = statement.executeQuery("SELECT account_id, balance FROM account ORDER BY account_id")) {
                    while (rows.next()) System.out.println(rows.getString(1) + "=" + rows.getBigDecimal(2));
                }
            } finally {
                Database.dropScratchSchema(admin, schema);
            }
        }
    }

    private static void print(String id, Result result) {
        System.out.println(id + " " + result);
    }

    private static void report(HikariDataSource pool, String[] args) throws Exception {
        if (args.length != 5) throw new IllegalArgumentException("Expected customer from-date until-date threshold");
        LocalDate from = LocalDate.parse(args[2]);
        LocalDate until = LocalDate.parse(args[3]);
        int threshold = Integer.parseInt(args[4]);
        if (!from.isBefore(until) || threshold < 0) throw new IllegalArgumentException("Invalid report bounds");
        new Reports().write(pool, new PrintWriter(System.out), args[1], from, until, threshold, args[0].equals("plans"));
    }

    private static void usage() {
        System.out.println("""
                Banking transaction engine
                  init
                  demo
                  server [PORT]
                  submit ID OPERATION SOURCE_OR_- DESTINATION_OR_- AMOUNT CHANNEL
                  reports CUSTOMER YYYY-MM-DD YYYY-MM-DD THRESHOLD
                  plans CUSTOMER YYYY-MM-DD YYYY-MM-DD THRESHOLD
                  benchmark [REQUEST_COUNT] [OUTPUT_DIRECTORY]
                Report end date is exclusive. See README for setup.
                """);
    }
}
