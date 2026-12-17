package dev.bankdemo.repository;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.bankdemo.EnvConfig;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

/** PostgreSQL connection pool factory and schema lifecycle helper. */
public record Database(String url, String user, String password) {
    public static Database fromEnvironment(String prefix, String fallbackUrl) {
        return fromConfig(EnvConfig.load(), prefix, fallbackUrl);
    }

    public static Database fromConfig(EnvConfig config, String prefix, String fallbackUrl) {
        String url = config.getOrDefault(prefix + "URL", fallbackUrl);
        String user = config.getOrDefault(prefix + "USER", "banking");
        String password = config.get(prefix + "PASSWORD");
        if (url == null || url.isBlank() || password == null || password.isBlank()) {
            throw new IllegalStateException("Set " + prefix + "URL and " + prefix + "PASSWORD in .env or environment");
        }
        return new Database(url, user, password);
    }

    public HikariDataSource open(String schema, int size, String applicationName) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setSchema(schema);
        config.setMaximumPoolSize(size);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(10_000);
        config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        config.addDataSourceProperty("ApplicationName", applicationName);
        config.addDataSourceProperty("socketTimeout", "30");
        return new HikariDataSource(config);
    }

    public static String createScratchSchema(HikariDataSource admin) throws SQLException {
        String schema = "bank_" + UUID.randomUUID().toString().replace("-", "");
        execute(admin, "CREATE SCHEMA " + schema);
        return schema;
    }

    public static void dropScratchSchema(HikariDataSource admin, String schema) throws SQLException {
        if (!schema.matches("bank_[0-9a-f]{32}")) throw new IllegalArgumentException("Invalid scratch schema");
        execute(admin, "DROP SCHEMA " + schema + " CASCADE");
    }

    public static void initialize(DataSource pool) throws SQLException {
        execute(pool, resource("/db/schema.sql"));
        execute(pool, resource("/db/seed.sql"));
    }

    /** Clears all runtime data and restores the seeded demo customers and accounts. */
    public static void resetDemoData(DataSource pool) throws SQLException {
        execute(pool, """
                TRUNCATE TABLE failed_transaction, transaction_audit, bank_transaction, account, customer
                RESTART IDENTITY CASCADE
                """);
        initialize(pool);
    }

    public static void execute(DataSource pool, String sql) throws SQLException {
        try (Connection connection = pool.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    public static String resource(String path) {
        try (var stream = Database.class.getResourceAsStream(path)) {
            if (stream == null) throw new IllegalArgumentException("Resource does not exist: " + path);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
