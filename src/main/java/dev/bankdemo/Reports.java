package dev.bankdemo;

import java.io.PrintWriter;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import javax.sql.DataSource;

final class Reports {
    private static final Set<String> PLAN_REPORTS = Set.of("customer_history", "daily_totals", "failure_reasons");
    private final Map<String, String> queries = new LinkedHashMap<>();

    Reports() {
        String rawSql = Database.resource("/db/reports.sql");
        for (String section : rawSql.split("(?m)^-- report: ")) {
            if (section.isBlank()) continue;
            int newline = section.indexOf('\n');
            queries.put(section.substring(0, newline).strip(), section.substring(newline + 1).strip());
        }
    }

    void write(DataSource source, PrintWriter out, String customer, LocalDate from, LocalDate until,
               int threshold, boolean plans) throws SQLException {
        try (var connection = source.getConnection()) {
            for (var entry : queries.entrySet()) {
                String report = entry.getKey();
                if (plans && !PLAN_REPORTS.contains(report)) continue;
                String prefix = plans ? "EXPLAIN (ANALYZE, BUFFERS) " : "";
                try (var statement = connection.prepareStatement(prefix + entry.getValue())) {
                    bind(statement, report, customer, from, until, threshold);
                    out.println("[" + report + "]");
                    try (var rows = statement.executeQuery()) {
                        int columns = rows.getMetaData().getColumnCount();
                        if (!plans) {
                            for (int column = 1; column <= columns; column++) {
                                if (column > 1) out.print('\t');
                                out.print(rows.getMetaData().getColumnLabel(column));
                            }
                            out.println();
                        }
                        while (rows.next()) {
                            for (int column = 1; column <= columns; column++) {
                                if (column > 1) out.print('\t');
                                out.print(rows.getString(column));
                            }
                            out.println();
                        }
                    }
                    out.println();
                }
            }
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
