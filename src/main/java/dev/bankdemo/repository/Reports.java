package dev.bankdemo.repository;

import java.io.PrintWriter;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.sql.DataSource;

/** Executes the five SQL analytical reports and optional EXPLAIN (ANALYZE, BUFFERS) plans. */
public final class Reports {
    public record ReportData(List<String> columns, List<List<String>> rows) {}

    private static final Set<String> PLAN_REPORTS = Set.of("customer_history", "daily_totals", "failure_reasons");
    private final Map<String, String> queries;

    public Reports() {
        Map<String, String> parsed = new LinkedHashMap<>();
        String rawSql = Database.resource("/db/reports.sql");
        for (String section : rawSql.split("(?m)^-- report: ")) {
            if (section.isBlank()) continue;
            int newline = section.indexOf('\n');
            if (newline < 0) continue;
            parsed.put(section.substring(0, newline).strip(), section.substring(newline + 1).strip());
        }
        this.queries = Collections.unmodifiableMap(parsed);
    }

    public Map<String, ReportData> collect(DataSource source, String customer, LocalDate from, LocalDate until,
                                            int threshold, boolean plans) throws SQLException {
        Map<String, ReportData> collected = new LinkedHashMap<>();
        try (var connection = source.getConnection()) {
            for (var entry : queries.entrySet()) {
                String report = entry.getKey();
                if (plans && !PLAN_REPORTS.contains(report)) continue;
                String prefix = plans ? "EXPLAIN (ANALYZE, BUFFERS) " : "";
                try (var statement = connection.prepareStatement(prefix + entry.getValue())) {
                    bind(statement, report, customer, from, until, threshold);
                    try (var rows = statement.executeQuery()) {
                        int columnCount = rows.getMetaData().getColumnCount();
                        List<String> columns = new ArrayList<>(columnCount);
                        for (int column = 1; column <= columnCount; column++) {
                            columns.add(rows.getMetaData().getColumnLabel(column));
                        }
                        List<List<String>> data = new ArrayList<>();
                        while (rows.next()) {
                            List<String> row = new ArrayList<>(columnCount);
                            for (int column = 1; column <= columnCount; column++) {
                                row.add(rows.getString(column));
                            }
                            data.add(row);
                        }
                        collected.put(report, new ReportData(columns, data));
                    }
                }
            }
        }
        return collected;
    }

    public void write(DataSource source, PrintWriter out, String customer, LocalDate from, LocalDate until,
                      int threshold, boolean plans) throws SQLException {
        for (var entry : collect(source, customer, from, until, threshold, plans).entrySet()) {
            ReportData data = entry.getValue();
            out.println("[" + entry.getKey() + "]");
            if (!plans) out.println(String.join("\t", data.columns()));
            for (List<String> row : data.rows()) {
                out.println(String.join("\t", row));
            }
            out.println();
        }
        out.flush();
        if (out.checkError()) throw new IllegalStateException("Could not write report output");
    }

    private static void bind(PreparedStatement statement, String report, String customer,
                             LocalDate from, LocalDate until, int threshold) throws SQLException {
        switch (report) {
            case "daily_totals" -> {
                statement.setObject(1, from.atStartOfDay().atOffset(ZoneOffset.UTC));
                statement.setObject(2, until.atStartOfDay().atOffset(ZoneOffset.UTC));
            }
            case "above_threshold" -> statement.setInt(1, threshold);
            case "customer_history" -> statement.setString(1, customer);
            default -> { }
        }
    }
}
