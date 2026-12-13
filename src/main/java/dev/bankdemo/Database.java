package dev.bankdemo;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

record Database(String url, String user, String password) {
    static Database fromEnvironment(String prefix, String fallbackUrl) {
        String url = System.getenv().getOrDefault(prefix + "URL", fallbackUrl);
        String user = System.getenv().getOrDefault(prefix + "USER", "banking");
        String password = System.getenv(prefix + "PASSWORD");
        if (url == null || url.isBlank() || password == null || password.isBlank()) {
            throw new IllegalStateException("Set " + prefix + "URL and " + prefix + "PASSWORD");
        }
        return new Database(url, user, password);
    }

    HikariDataSource open(String schema, int size, String applicationName) {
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

    static String createScratchSchema(HikariDataSource admin) throws SQLException {
        String schema = "bank_" + UUID.randomUUID().toString().replace("-", "");
        execute(admin, "CREATE SCHEMA " + schema);
        return schema;
    }

    static void dropScratchSchema(HikariDataSource admin, String schema) throws SQLException {
        if (!schema.matches("bank_[0-9a-f]{32}")) throw new IllegalArgumentException("Invalid scratch schema");
        execute(admin, "DROP SCHEMA " + schema + " CASCADE");
    }

    static void initialize(DataSource pool) throws SQLException {
        execute(pool, resource("/db/schema.sql"));
        execute(pool, resource("/db/seed.sql"));
    }

    static void execute(DataSource pool, String sql) throws SQLException {
        try (Connection connection = pool.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    static String resource(String path) {
        try (var stream = Database.class.getResourceAsStream(path)) {
            if (stream == null) throw new IllegalArgumentException("Resource does not exist: " + path);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
