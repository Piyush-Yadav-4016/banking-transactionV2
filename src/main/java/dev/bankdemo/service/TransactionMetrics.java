package dev.bankdemo.service;

import dev.bankdemo.model.Result;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Micrometer counters and latency timer for transaction outcomes. */
public final class TransactionMetrics {
    private final MeterRegistry registry;
    private final Map<Result.Outcome, Counter> counters = new EnumMap<>(Result.Outcome.class);
    private final Timer durationTimer;

    public TransactionMetrics() {
        this(new SimpleMeterRegistry());
    }

    public TransactionMetrics(MeterRegistry registry) {
        this.registry = registry;
        for (Result.Outcome outcome : Result.Outcome.values()) {
            counters.put(outcome, Counter.builder("bank.transactions." + outcome.name().toLowerCase())
                    .description("Count of transactions with outcome " + outcome.name())
                    .register(registry));
        }
        this.durationTimer = Timer.builder("bank.transactions.duration")
                .description("Transaction processing duration")
                .register(registry);
    }

    public void record(Result.Outcome outcome, long elapsedNanos) {
        Counter counter = counters.get(outcome);
        if (counter != null) counter.increment();
        durationTimer.record(Math.max(0L, elapsedNanos), TimeUnit.NANOSECONDS);
    }

    public MeterRegistry registry() {
        return registry;
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> map = new LinkedHashMap<>();
        for (Result.Outcome outcome : Result.Outcome.values()) {
            map.put(outcome.name().toLowerCase(), (long) counters.get(outcome).count());
        }
        map.put("totalTimed", durationTimer.count());
        map.put("meanMs", Math.round(durationTimer.mean(TimeUnit.MILLISECONDS) * 100.0) / 100.0);
        map.put("maxMs", Math.round(durationTimer.max(TimeUnit.MILLISECONDS) * 100.0) / 100.0);
        return map;
    }
}
