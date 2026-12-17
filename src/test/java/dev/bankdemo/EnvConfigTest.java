package dev.bankdemo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class EnvConfigTest {
    @Test
    void parsesCommentsQuotesExportsAndUrls() {
        String raw = """
                # Database configuration
                BANK_DB_URL="jdbc:postgresql://localhost:5432/banking?sslmode=disable"
                export BANK_DB_USER='banking'
                BANK_DB_PASSWORD=secret=123 # inline comment
                EMPTY_VAL=
                """;
        EnvConfig config = new EnvConfig(EnvConfig.parse(raw));
        assertEquals("jdbc:postgresql://localhost:5432/banking?sslmode=disable", config.get("BANK_DB_URL"));
        assertEquals("banking", config.get("BANK_DB_USER"));
        assertEquals("secret=123", config.get("BANK_DB_PASSWORD"));
        assertEquals("fallback", config.getOrDefault("EMPTY_VAL", "fallback"));
        assertEquals(8080, config.getInt("BANK_API_PORT", 8080));
    }

    @Test
    void loadsFromFileAndFallsBackGracefullyWhenMissing(@TempDir Path dir) throws Exception {
        assertEquals("default", EnvConfig.load(dir.resolve("missing.env")).getOrDefault("MISSING_KEY", "default"));

        Path envFile = dir.resolve(".env");
        Files.writeString(envFile, "BANK_API_PORT=9090\n");
        EnvConfig loaded = EnvConfig.load(envFile);
        assertEquals(9090, loaded.getInt("BANK_API_PORT", 8080));
    }
}
