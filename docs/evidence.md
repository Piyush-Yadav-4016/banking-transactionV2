# Demo and submission evidence

## Demo sequence

1. Run `init` and the repeatable `demo` command from the README. Point out the deposit and replay and the two competing withdrawals.
2. Run `mvn -Ppostgres test` with the disposable test database configured. Show the assertions for both valid race outcomes, the eight simultaneous duplicates and the transfer rollback.
3. Show the five SQL reports and open the three captured plans. Explain one estimate, one observed scan type and one actual row count from each plan.
4. Present the four benchmark rows and explain what the observed wait samples support. Keep elapsed time and throughput alongside resolved-outcome and balance reconciliation counts.

## Log format

The following illustrates the expected format. Capture real lines in your demo log and use those as evidence.

```text
timestamp=2026-11-22T10:00:00.100Z level=INFO thread=bank-worker-1 logger=dev.bankdemo.transactions tx_id=DEMO-7000 correlation=00000000-0000-4000-8000-000000000001 source=***-A destination=- operation=WITHDRAWAL outcome=SUCCESS canonical=SUCCESS duration_ms=7 error_category=null
timestamp=2026-11-22T10:00:00.102Z level=WARN thread=bank-worker-2 logger=dev.bankdemo.transactions tx_id=DEMO-5000 correlation=00000000-0000-4000-8000-000000000002 source=***-A destination=- operation=WITHDRAWAL outcome=REJECTED canonical=REJECTED duration_ms=9 error_category=INSUFFICIENT_BALANCE
```

The demo scratch schema is removed when the command ends. Use a persistent seed transaction for audit inspection, or inspect the assertions and console log during the PostgreSQL test run.

## Benchmark interpretation

- Record hardware, database location, Java and PostgreSQL versions, logging level and workload count alongside each result set. The harness logs runtime settings in `environment.txt`.
- Timing starts immediately before the batch and stops after outcome collection. Database schema creation, seed loading, workload generation, reconciliation and query plans run outside that interval. Worker startup, connection acquisition and application logging are included.
- Compare resolved-request TPS with committed-success TPS. A replay or rejection takes work but applies no new monetary operation.
- Compare active wait-event increments. `Lock` events may indicate contention. `IO` and WAL-related waits can suggest disk or commit pressure. The sampler observes sessions periodically, so zero samples for a wait type do not rule out short waits.
- If a worker count looks unusually fast or slow, repeat the full run in a new output directory and compare the median across runs. Use measured numbers and retain raw output.
- For database plans, note whether the planner uses sequential, bitmap or index scans, how actual rows compare with estimates, and whether buffers were read from disk or were already cached.

Performance figures and query plans are generated when the benchmark runs against PostgreSQL.
