package dev.bankdemo;

import dev.bankdemo.model.Request;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RequestTest {
    @Test
    void canonicalizesEquivalentAmountsAndEnumNames() {
        var first = new Request("TX-1", "deposit", null, "A", "100.00", "web");
        var second = new Request("TX-1", "DEPOSIT", null, "A", "1E2", "WEB");
        assertEquals(first, second);
        assertNull(first.validationError());
    }

    @Test
    void validatesPositiveAmountAndDatabasePrecision() {
        for (String invalid : List.of("0", "-1", "0.001", "999999999999999999.99", "1E60000", "NaN", "")) {
            assertEquals("INVALID_AMOUNT", new Request("TX-1", "DEPOSIT", null, "A", invalid, "WEB").validationError());
        }
        assertNull(new Request("TX-1", "DEPOSIT", null, "A", "99999999999999999.99", "WEB").validationError());
    }

    @Test
    void rejectsMalformedIdsAndOperationShapes() {
        assertFalse(new Request("bad id", "DEPOSIT", null, "A", "10", "WEB").hasValidId());
        assertEquals("SAME_ACCOUNT", new Request("TX-1", "TRANSFER", "A", "A", "10", "WEB").validationError());
        assertEquals("INVALID_ACCOUNT_REFERENCE",
                new Request("TX-1", "WITHDRAWAL", "A", "B", "10", "ATM").validationError());
        assertEquals("INVALID_OPERATION", new Request("TX-1", "OTHER", null, "A", "10", "ATM").validationError());
    }

    @Test
    void benchmarkGeneratesRepeatableRequestsWithExactDuplicates() {
        var requests = Benchmark.workload(120);
        assertEquals(requests, Benchmark.workload(120));
        assertEquals(120, requests.size());
        assertEquals(114, requests.stream().map(Request::id).distinct().count());
        assertEquals(requests.get(18), requests.get(19));
    }

    @Test
    void batchRejectsNonPositiveWorkerCount() {
        assertThrows(IllegalArgumentException.class, () -> Batch.run(null, List.of(), 0, result -> {}));
    }
}
