package dev.bankdemo;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JsonTest {
    @Test
    void roundTripsObjectsArraysEscapesAndNulls() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", "TX-\"1\"\n");
        payload.put("active", true);
        payload.put("reason", null);
        payload.put("items", List.of(Map.of("amount", "125.50", "workers", 2)));

        String encoded = Json.stringify(payload);
        Map<String, Object> decoded = Json.parseObject(encoded);

        assertEquals("TX-\"1\"\n", Json.asString(decoded, "id"));
        assertEquals("true", Json.asString(decoded, "active"));
        assertNull(Json.asString(decoded, "reason"));
        assertTrue(decoded.get("items") instanceof List<?>);
    }

    @Test
    void rejectsMalformedJson() {
        assertThrows(IllegalArgumentException.class, () -> Json.parseObject("{bad}"));
        assertThrows(IllegalArgumentException.class, () -> Json.parseObject("[]"));
        assertThrows(IllegalArgumentException.class, () -> Json.parseObject("{\"a\":1} trailing"));
    }
}
