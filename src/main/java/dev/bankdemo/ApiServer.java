package dev.bankdemo;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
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

/** Lightweight REST API exposing the banking transaction engine to the frontend. */
final class ApiServer implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ApiServer.class);
    private static final int MAX_BODY_BYTES = 1_048_576;

    private final DataSource dataSource;
    private final TransactionService service;
    private final Reports reports = new Reports();
    private final HttpServer server;
    private final ExecutorService executor;

    ApiServer(DataSource dataSource, int port) throws IOException {
        this.dataSource = dataSource;
        this.service = new TransactionService(dataSource);
        this.executor = Executors.newFixedThreadPool(16);
        this.server = HttpServer.create(new InetSocketAddress(port), 0);
        this.server.setExecutor(executor);
        registerRoutes();
    }

    void start() {
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(1);
        executor.shutdownNow();
    }

    private void registerRoutes() {
        server.createContext("/api/health", exchange -> handle(exchange, this::health));
        server.createContext("/api/init", exchange -> handle(exchange, this::initDb));
        server.createContext("/api/accounts", exchange -> handle(exchange, this::accounts));
        server.createContext("/api/transactions/batch", exchange -> handle(exchange, this::submitBatch));
        server.createContext("/api/transactions", exchange -> handle(exchange, this::transactions));
        server.createContext("/api/audits", exchange -> handle(exchange, this::audits));
        server.createContext("/api/reports", exchange -> handle(exchange, ex -> runReports(ex, false)));
        server.createContext("/api/plans", exchange -> handle(exchange, ex -> runReports(ex, true)));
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
        sendJson(exchange, 200, Map.of("initialized", true, "accounts", fetchAccounts()));
    }

    private void accounts(HttpExchange exchange) throws Exception {
        requireMethod(exchange, "GET");
        sendJson(exchange, 200, Map.of("accounts", fetchAccounts()));
    }

    private void transactions(HttpExchange exchange) throws Exception {
        String method = exchange.getRequestMethod().toUpperCase();
        switch (method) {
            case "GET" -> {
                int limit = parseIntParam(queryParams(exchange), "limit", 50, 1, 200);
                sendJson(exchange, 200, Map.of("transactions", fetchTransactions(limit)));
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
        sendJson(exchange, 200, Map.of("audits", rows));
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

    private List<Map<String, Object>> fetchAccounts() throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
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
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("accountId", rs.getString("account_id"));
                row.put("customerId", rs.getString("customer_id"));
                row.put("customerName", rs.getString("customer_name"));
                row.put("customerContact", rs.getString("customer_contact"));
                row.put("balance", rs.getBigDecimal("balance").toPlainString());
                row.put("active", rs.getBoolean("active"));
                rows.add(row);
            }
        }
        return rows;
    }

    private List<Map<String, Object>> fetchTransactions(int limit) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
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
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("transactionId", rs.getString("transaction_id"));
                    row.put("operation", rs.getString("operation"));
                    row.put("source", firstNonNull(rs.getString("source_account_id"), rs.getString("source_request")));
                    row.put("destination", firstNonNull(rs.getString("destination_account_id"), rs.getString("destination_request")));
                    var amount = rs.getBigDecimal("amount");
                    row.put("amount", amount != null ? amount.toPlainString() : rs.getString("amount_request"));
                    row.put("channel", rs.getString("channel"));
                    row.put("status", rs.getString("status"));
                    row.put("errorCategory", rs.getString("error_category"));
                    row.put("reason", rs.getString("reason"));
                    row.put("createdAt", rs.getString("created_at"));
                    row.put("completedAt", rs.getString("completed_at"));
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    private static Request toRequest(Map<String, Object> body) {
        return new Request(
                Json.asString(body, "id"),
                Json.asString(body, "operation"),
                normalizeRef(Json.asString(body, "source")),
                normalizeRef(Json.asString(body, "destination")),
                Json.asString(body, "amount"),
                Json.asString(body, "channel"));
    }

    private static String normalizeRef(String value) {
        return value == null || value.isBlank() || "-".equals(value.strip()) ? null : value;
    }

    private static Map<String, Object> toResultMap(String requestId, Result result) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", requestId);
        map.put("outcome", result.outcome().name());
        map.put("canonicalStatus", result.canonicalStatus());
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

    private static String firstNonNull(String preferred, String fallback) {
        return preferred != null ? preferred : fallback;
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
