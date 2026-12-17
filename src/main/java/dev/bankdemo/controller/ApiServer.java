package dev.bankdemo.controller;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.bankdemo.Json;
import dev.bankdemo.model.Account;
import dev.bankdemo.model.Customer;
import dev.bankdemo.model.Request;
import dev.bankdemo.model.Result;
import dev.bankdemo.model.Transaction;
import dev.bankdemo.repository.Database;
import dev.bankdemo.repository.JdbcTransactionRepository;
import dev.bankdemo.repository.Reports;
import dev.bankdemo.service.PendingTransactionCleanupJob;
import dev.bankdemo.service.TransactionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Lightweight REST API exposing transactions, accounts, customers, reports, and metrics. */
public final class ApiServer implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ApiServer.class);
    private static final int MAX_BODY_BYTES = 1_048_576;

    private final DataSource dataSource;
    private final JdbcTransactionRepository repository;
    private final TransactionService service;
    private final PendingTransactionCleanupJob cleanupJob;
    private final Reports reports = new Reports();
    private final HttpServer server;
    private final ExecutorService executor;

    public ApiServer(DataSource dataSource, int port) throws IOException {
        this.dataSource = dataSource;
        this.repository = new JdbcTransactionRepository(dataSource);
        this.service = new TransactionService(dataSource);
        this.cleanupJob = new PendingTransactionCleanupJob(repository, service);
        this.executor = Executors.newFixedThreadPool(16);
        this.server = HttpServer.create(new InetSocketAddress(port), 0);
        this.server.setExecutor(executor);
        registerRoutes();
    }

    public void start() {
        server.start();
        cleanupJob.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        cleanupJob.close();
        server.stop(1);
        executor.shutdownNow();
    }

    private void registerRoutes() {
        server.createContext("/api/health", exchange -> handle(exchange, this::health));
        server.createContext("/api/init", exchange -> handle(exchange, this::initDb));
        server.createContext("/api/reset", exchange -> handle(exchange, this::resetDemo));
        server.createContext("/api/customers", exchange -> handle(exchange, this::customers));
        server.createContext("/api/accounts/status", exchange -> handle(exchange, this::accountStatus));
        server.createContext("/api/accounts", exchange -> handle(exchange, this::accounts));
        server.createContext("/api/transactions/batch", exchange -> handle(exchange, this::submitBatch));
        server.createContext("/api/transactions", exchange -> handle(exchange, this::transactions));
        server.createContext("/api/audits", exchange -> handle(exchange, this::audits));
        server.createContext("/api/reports", exchange -> handle(exchange, ex -> runReports(ex, false)));
        server.createContext("/api/plans", exchange -> handle(exchange, ex -> runReports(ex, true)));
        server.createContext("/api/metrics", exchange -> handle(exchange, this::metrics));
    }

    @FunctionalInterface
    private interface RouteHandler {
        void handle(HttpExchange exchange) throws Exception;
    }

    private void handle(HttpExchange exchange, RouteHandler handler) throws IOException {
        addCorsHeaders(exchange.getResponseHeaders());
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }
        try {
            handler.handle(exchange);
        } catch (IllegalArgumentException badRequest) {
            sendJson(exchange, 400, Map.of("error", badRequest.getMessage()));
        } catch (MethodNotAllowedException notAllowed) {
            sendJson(exchange, 405, Map.of("error", notAllowed.getMessage()));
        } catch (SQLException dbError) {
            LOG.error("Database error handling {} {}", exchange.getRequestMethod(), exchange.getRequestURI(), dbError);
            sendJson(exchange, 500, Map.of("error", "Database operation failed", "sqlState", String.valueOf(dbError.getSQLState())));
        } catch (Exception unexpected) {
            LOG.error("Unexpected error handling {} {}", exchange.getRequestMethod(), exchange.getRequestURI(), unexpected);
            sendJson(exchange, 500, Map.of("error", "Internal server error"));
        }
    }

    private void health(HttpExchange exchange) throws Exception {
        requireMethod(exchange, "GET");
        try (Connection connection = dataSource.getConnection();
             var st = connection.createStatement();
             var rs = st.executeQuery("""
                     SELECT current_schema(),
                            to_regclass('account') IS NOT NULL AS initialized
                     """)) {
            rs.next();
            boolean initialized = rs.getBoolean(2);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "ok");
            body.put("database", "connected");
            body.put("schema", rs.getString(1));
            body.put("initialized", initialized);
            if (initialized) {
                body.put("accountsCount", scalar(connection, "SELECT count(*) FROM account"));
                body.put("transactionsCount", scalar(connection, "SELECT count(*) FROM bank_transaction"));
            } else {
                body.put("accountsCount", 0);
                body.put("transactionsCount", 0);
            }
            sendJson(exchange, 200, body);
        }
    }

    private void initDb(HttpExchange exchange) throws Exception {
        requireMethod(exchange, "POST");
        Database.initialize(dataSource);
        sendJson(exchange, 200, Map.of("initialized", true, "accounts", formatAccounts(repository.listAccounts())));
    }

    private void resetDemo(HttpExchange exchange) throws Exception {
        requireMethod(exchange, "POST");
        Database.resetDemoData(dataSource);
        sendJson(exchange, 200, Map.of("reset", true, "accounts", formatAccounts(repository.listAccounts())));
    }

    private void customers(HttpExchange exchange) throws Exception {
        String method = exchange.getRequestMethod().toUpperCase();
        switch (method) {
            case "GET" -> sendJson(exchange, 200, Map.of("customers", formatCustomers(repository.listCustomers())));
            case "POST" -> {
                Map<String, Object> body = Json.parseObject(readBody(exchange));
                String customerId = requireNonBlank(Json.asString(body, "customerId"), "customerId");
                String name = requireNonBlank(Json.asString(body, "name"), "name");
                String contact = Json.asString(body, "contact");
                Customer created = repository.createCustomer(customerId, name, contact);
                sendJson(exchange, 201, Map.of(
                        "customerId", created.customerId(),
                        "name", created.name(),
                        "contact", created.contact()));
            }
            default -> throw new MethodNotAllowedException("Supported methods: GET, POST");
        }
    }

    private void accounts(HttpExchange exchange) throws Exception {
        String method = exchange.getRequestMethod().toUpperCase();
        switch (method) {
            case "GET" -> sendJson(exchange, 200, Map.of("accounts", formatAccounts(repository.listAccounts())));
            case "POST" -> {
                Map<String, Object> body = Json.parseObject(readBody(exchange));
                String accountId = requireNonBlank(Json.asString(body, "accountId"), "accountId");
                String customerId = requireNonBlank(Json.asString(body, "customerId"), "customerId");
                String rawBalance = Json.asString(body, "balance");
                BigDecimal balance = rawBalance == null || rawBalance.isBlank()
                        ? BigDecimal.ZERO.setScale(2)
                        : new BigDecimal(rawBalance.strip());
                boolean active = !"false".equalsIgnoreCase(Json.asString(body, "active"));
                Account created = repository.createAccount(accountId, customerId, balance, active);
                sendJson(exchange, 201, Map.of(
                        "accountId", created.id(),
                        "customerId", created.customerId(),
                        "balance", created.balance().toPlainString(),
                        "active", created.active()));
            }
            default -> throw new MethodNotAllowedException("Supported methods: GET, POST");
        }
    }

    private void accountStatus(HttpExchange exchange) throws Exception {
        requireMethod(exchange, "POST");
        Map<String, Object> body = Json.parseObject(readBody(exchange));
        String accountId = requireNonBlank(Json.asString(body, "accountId"), "accountId");
        String rawActive = Json.asString(body, "active");
        if (rawActive == null) throw new IllegalArgumentException("Field 'active' is required");
        boolean active = Boolean.parseBoolean(rawActive);
        boolean updated = repository.setAccountActive(accountId, active);
        if (!updated) {
            sendJson(exchange, 404, Map.of("error", "Account not found: " + accountId));
            return;
        }
        sendJson(exchange, 200, Map.of("accountId", accountId, "active", active));
    }

    private void transactions(HttpExchange exchange) throws Exception {
        String method = exchange.getRequestMethod().toUpperCase();
        switch (method) {
            case "GET" -> {
                int limit = parseIntParam(queryParams(exchange), "limit", 50, 1, 200);
                sendJson(exchange, 200, Map.of("transactions", formatTransactions(repository.listTransactions(limit))));
            }
            case "POST" -> {
                Request request = toRequest(Json.parseObject(readBody(exchange)));
                Result result = service.process(request);
                sendJson(exchange, statusForOutcome(result.outcome()), toResultMap(request.id(), result));
            }
            default -> throw new MethodNotAllowedException("Supported methods: GET, POST");
        }
    }

    private void submitBatch(HttpExchange exchange) throws Exception {
        requireMethod(exchange, "POST");
        Map<String, Object> payload = Json.parseObject(readBody(exchange));
        Object rawRequests = payload.get("requests");
        if (!(rawRequests instanceof List<?> items) || items.isEmpty()) {
            throw new IllegalArgumentException("Field 'requests' must be a non-empty array");
        }
        if (items.size() > 100) {
            throw new IllegalArgumentException("Batch endpoint accepts at most 100 requests per call");
        }
        List<Request> requests = new ArrayList<>(items.size());
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> rawMap)) {
                throw new IllegalArgumentException("Each item in 'requests' must be an object");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) rawMap;
            requests.add(toRequest(map));
        }

        int workers = Math.max(1, Math.min(20, Json.asInt(payload, "workers", requests.size())));
        long started = System.nanoTime();
        List<Map<String, Object>> results = runConcurrentRace(requests, workers);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        sendJson(exchange, 200, Map.of(
                "workers", workers,
                "count", results.size(),
                "elapsedMs", elapsedMs,
                "results", results));
    }

    private List<Map<String, Object>> runConcurrentRace(List<Request> requests, int workers) throws Exception {
        int poolSize = Math.min(workers, requests.size());
        var pool = Executors.newFixedThreadPool(poolSize);
        var ready = new CountDownLatch(requests.size());
        var start = new CountDownLatch(1);
        List<Future<Map<String, Object>>> futures = new ArrayList<>(requests.size());
        try {
            if (poolSize >= requests.size()) {
                for (Request request : requests) {
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        if (!start.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Race barrier timed out");
                        }
                        return toResultMap(request.id(), service.process(request));
                    }));
                }
                if (!ready.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Workers failed to reach start barrier");
                }
                start.countDown();
            } else {
                for (Request request : requests) {
                    futures.add(pool.submit(() -> toResultMap(request.id(), service.process(request))));
                }
            }
            List<Map<String, Object>> results = new ArrayList<>(requests.size());
            for (Future<Map<String, Object>> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            start.countDown();
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    private void audits(HttpExchange exchange) throws Exception {
        requireMethod(exchange, "GET");
        int limit = parseIntParam(queryParams(exchange), "limit", 50, 1, 200);
        sendJson(exchange, 200, Map.of("audits", repository.listAudits(limit)));
    }

    private void runReports(HttpExchange exchange, boolean plans) throws Exception {
        requireMethod(exchange, "GET");
        Map<String, String> params = queryParams(exchange);
        String customer = params.getOrDefault("customer", "C-DEMO-1");
        LocalDate from = LocalDate.parse(params.getOrDefault("from", "2026-01-01"));
        LocalDate until = LocalDate.parse(params.getOrDefault("until", "2030-01-01"));
        int threshold = parseIntParam(params, "threshold", 0, 0, 1_000_000);
        if (!from.isBefore(until)) {
            throw new IllegalArgumentException("Report 'from' date must be before 'until' date");
        }
        var collected = reports.collect(dataSource, customer, from, until, threshold, plans);
        Map<String, Object> formatted = new LinkedHashMap<>();
        for (var entry : collected.entrySet()) {
            formatted.put(entry.getKey(), Map.of(
                    "columns", entry.getValue().columns(),
                    "rows", entry.getValue().rows()));
        }
        sendJson(exchange, 200, Map.of(
                "customer", customer,
                "from", from.toString(),
                "until", until.toString(),
                "threshold", threshold,
                "plans", plans,
                "reports", formatted));
    }

    private void metrics(HttpExchange exchange) throws Exception {
        requireMethod(exchange, "GET");
        sendJson(exchange, 200, service.metrics().snapshot());
    }

    private static List<Map<String, Object>> formatCustomers(List<Customer> customers) {
        List<Map<String, Object>> rows = new ArrayList<>(customers.size());
        for (Customer c : customers) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("customerId", c.customerId());
            row.put("name", c.name());
            row.put("contact", c.contact());
            rows.add(row);
        }
        return rows;
    }

    private static List<Map<String, Object>> formatAccounts(List<Account> accounts) {
        List<Map<String, Object>> rows = new ArrayList<>(accounts.size());
        for (Account a : accounts) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("accountId", a.id());
            row.put("customerId", a.customerId());
            row.put("customerName", a.customerName());
            row.put("customerContact", a.customerContact());
            row.put("balance", a.balance().toPlainString());
            row.put("active", a.active());
            rows.add(row);
        }
        return rows;
    }

    private static List<Map<String, Object>> formatTransactions(List<Transaction> transactions) {
        List<Map<String, Object>> rows = new ArrayList<>(transactions.size());
        for (Transaction t : transactions) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("transactionId", t.transactionId());
            row.put("operation", t.operation());
            row.put("source", t.source());
            row.put("destination", t.destination());
            row.put("amount", t.amount());
            row.put("channel", t.channel());
            row.put("status", t.status());
            row.put("errorCategory", t.errorCategory());
            row.put("reason", t.reason());
            row.put("createdAt", t.createdAt());
            row.put("completedAt", t.completedAt());
            rows.add(row);
        }
        return rows;
    }

    // Accepts both the PDF sample JSON keys (transactionId, type, sourceAccount, destinationAccount, amount)
    // and legacy keys (id, operation, source, destination, channel). Channel defaults to WEB when omitted.
    private static Request toRequest(Map<String, Object> body) {
        String id = firstNonBlank(Json.asString(body, "transactionId"), Json.asString(body, "id"));
        String operation = firstNonBlank(Json.asString(body, "type"), Json.asString(body, "operation"));
        String source = firstNonBlank(Json.asString(body, "sourceAccount"), Json.asString(body, "source"));
        String destination = firstNonBlank(Json.asString(body, "destinationAccount"), Json.asString(body, "destination"));
        String amount = Json.asString(body, "amount");
        String channel = Json.asString(body, "channel");
        if (channel == null || channel.isBlank()) channel = "WEB";
        return new Request(id, operation, normalizeRef(source), normalizeRef(destination), amount, channel);
    }

    private static String normalizeRef(String value) {
        return value == null || value.isBlank() || "-".equals(value.strip()) ? null : value;
    }

    private static String firstNonBlank(String primary, String fallback) {
        return primary != null && !primary.isBlank() ? primary : fallback;
    }

    private static String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Field '" + field + "' is required");
        return value.strip();
    }

    private static Map<String, Object> toResultMap(String requestId, Result result) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("transactionId", requestId);
        map.put("id", requestId);
        map.put("outcome", result.outcome().name());
        map.put("canonicalStatus", result.canonicalStatus());
        map.put("errorCategory", result.errorCategory() == null ? null : result.errorCategory().name());
        map.put("reason", result.reason());
        map.put("correlationId", result.correlationId() == null ? null : result.correlationId().toString());
        return map;
    }

    private static int statusForOutcome(Result.Outcome outcome) {
        return switch (outcome) {
            case SUCCESS, REPLAY -> 200;
            case REJECTED -> 422;
            case CONFLICT -> 409;
            case FAILED -> 500;
            case UNRESOLVED -> 503;
        };
    }

    private static int scalar(Connection connection, String sql) throws SQLException {
        try (var st = connection.createStatement(); var rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static void requireMethod(HttpExchange exchange, String expected) throws MethodNotAllowedException {
        if (!expected.equalsIgnoreCase(exchange.getRequestMethod())) {
            throw new MethodNotAllowedException("Method not allowed; expected " + expected);
        }
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            byte[] bytes = in.readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                throw new IllegalArgumentException("Request body exceeds 1 MiB limit");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static Map<String, String> queryParams(HttpExchange exchange) {
        Map<String, String> params = new LinkedHashMap<>();
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) return params;
        for (String pair : query.split("&")) {
            int idx = pair.indexOf('=');
            String key = URLDecoder.decode(idx >= 0 ? pair.substring(0, idx) : pair, StandardCharsets.UTF_8);
            String value = idx >= 0 ? URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8) : "";
            params.put(key, value);
        }
        return params;
    }

    private static int parseIntParam(Map<String, String> params, String name, int fallback, int min, int max) {
        String raw = params.get(name);
        if (raw == null || raw.isBlank()) return fallback;
        int parsed;
        try {
            parsed = Integer.parseInt(raw.strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Query parameter '" + name + "' must be an integer");
        }
        if (parsed < min || parsed > max) {
            throw new IllegalArgumentException("Query parameter '" + name + "' must be between " + min + " and " + max);
        }
        return parsed;
    }

    private static void addCorsHeaders(Headers headers) {
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Content-Type");
    }

    private static void sendJson(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = Json.stringify(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static final class MethodNotAllowedException extends Exception {
        MethodNotAllowedException(String message) { super(message); }
    }
}
