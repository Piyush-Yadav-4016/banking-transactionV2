# Demo and submission evidence

## Demo sequence

1. Run `init` and the repeatable `demo` command from the README. Point out the deposit and replay and the two competing withdrawals.
2. Run `mvn -Ppostgres test` with the disposable test database configured. Show the assertions for both valid race outcomes, the eight simultaneous duplicates, the `DuplicateTransactionException` conflict check, and the transfer rollback.
3. Show the five SQL reports and open the three captured plans in `docs/evidence/query-plans.txt`.
4. Present the four benchmark rows in `docs/evidence/results.csv` and explain what the observed wait samples support.

## Captured `demo.log` evidence

Captured from `mvn compile exec:java "-Dexec.args=demo" 2> demo.log` (saved in `docs/evidence/demo.log`):

```text
timestamp=2026-12-16T17:44:53.690Z level=INFO thread=dev.bankdemo.Main.main() logger=d.bankdemo.transactions tx_id=DEMO-DEP correlation=790552d1-5d4c-45ad-a992-f591b6d29da1 source=- destination=***-B operation=DEPOSIT outcome=SUCCESS canonical=SUCCESS duration_ms=74 error_category=null
timestamp=2026-12-16T17:44:53.730Z level=INFO thread=dev.bankdemo.Main.main() logger=d.bankdemo.transactions tx_id=DEMO-DEP correlation=06389d4e-081e-4564-99a6-6f3d1e0db061 source=- destination=***-B operation=DEPOSIT outcome=REPLAY canonical=SUCCESS duration_ms=4 error_category=null
timestamp=2026-12-16T17:44:53.750Z level=INFO thread=bank-worker-1 logger=d.bankdemo.transactions tx_id=DEMO-7000 correlation=8b9601f6-69b7-474b-95c0-78960b80e05c source=***-A destination=- operation=WITHDRAWAL outcome=SUCCESS canonical=SUCCESS duration_ms=9 error_category=null
timestamp=2026-12-16T17:44:53.763Z level=WARN thread=bank-worker-2 logger=d.bankdemo.transactions tx_id=DEMO-5000 correlation=ff77b258-1071-4c24-8128-75d563d7a7ba source=***-A destination=- operation=WITHDRAWAL outcome=REJECTED canonical=REJECTED duration_ms=22 error_category=INSUFFICIENT_BALANCE
timestamp=2026-12-16T17:44:53.777Z level=INFO thread=dev.bankdemo.Main.main() logger=d.bankdemo.transactions tx_id=DEMO-TRANSFER correlation=24797df4-424d-4377-97b4-4712dc475e1c source=***-B destination=***-A operation=TRANSFER outcome=SUCCESS canonical=SUCCESS duration_ms=12 error_category=null
```

- `DEMO-DEP` applies the `₹100` deposit once (`outcome=SUCCESS`) and returns `outcome=REPLAY` with `canonical=SUCCESS` on the immediate retry.
- `DEMO-7000` and `DEMO-5000` race against `ACC-A` (`₹10,000` opening balance): `DEMO-7000` acquires the row lock first and commits (`ACC-A` drops to `₹3,000`), causing `DEMO-5000` to fail with `outcome=REJECTED` and `error_category=INSUFFICIENT_BALANCE`.
- `DEMO-TRANSFER` moves `₹50` from `ACC-B` to `ACC-A`, leaving `ACC-A=3050.00`, `ACC-B=2050.00`, `ACC-INACTIVE=500.00`.

---

## 50,000-transaction benchmark results (1, 5, 10, 20 workers)

### Environment (`docs/evidence/environment.txt`)

- **JVM:** Java `17.0.21` (`Windows 11 amd64`, `8` visible processors)
- **Database:** PostgreSQL `19.0` on `localhost:5432`
- **Workload:** `50,000` requests/run (`seed=20261122`, `128` accounts, opening balance `₹100,000`), HikariCP `connection_pool_limit=20`, `BANK_LOG_LEVEL=INFO`, wait sampler interval `250 ms`

### Worker comparison (`docs/evidence/results.csv`)

| Workers | Elapsed (s) | Resolved TPS | Committed TPS | Success | Rejected | Replay | Mismatches | Wait Samples | Top Observed DB Wait Events |
| :---: | ---: | ---: | ---: | ---: | ---: | ---: | :---: | ---: | :--- |
| **1** | `142.865` | `349.981` | `318.028` | `45,435` | `2,065` | `2,500` | `0` | `550` | `IO:WalWrite=75`, `Client:ClientRead=13`, `IO:DataFileExtend=1` |
| **5** | `46.633` | `1,072.202` | `974.310` | `45,435` | `2,065` | `2,500` | `0` | `179` | `LWLock:WALWrite=103`, `IO:WalWrite=94`, `Client:ClientRead=52`, `Lock:transactionid=34`, `LWLock:MultiXactGen=4` |
| **10** | `40.704` | `1,228.382` | `1,116.231` | `45,435` | `2,065` | `2,500` | `0` | `156` | `LWLock:WALWrite=227`, `IO:WalWrite=79`, `Lock:transactionid=55`, `Client:ClientRead=47`, `Buffer:BufferExclusive=24`, `Buffer:BufferShared=11` |
| **20** | `41.598` | `1,201.990` | `1,092.249` | `45,435` | `2,065` | `2,500` | `0` | `160` | `LWLock:WALWrite=374`, `Lock:transactionid=144`, `Client:ClientRead=73`, `IO:WalWrite=69`, `Buffer:BufferExclusive=51`, `Buffer:BufferShared=44`, `LWLock:XidGen=41`, `LWLock:MultiXactGen=37`, `Lock:tuple=7`, `Timeout:SpinDelay=3` |

All four runs recorded `0` `failed`, `0` `conflict`, `0` `unresolved`, `0` `balance_mismatches`, `0` `pending`, `0` `canonical_count_delta`, and `0` `audit_count_delta`.

### Diminishing-returns & DB-bottleneck analysis

1. **1 → 5 workers (3.06× speedup, `350.0` → `1,072.2` TPS):**
   With 1 worker, throughput is dominated by sequential JDBC round-trips and synchronous `IO:WalWrite` commits (`75` samples). Increasing to 5 workers overlaps JVM/network round-trips and allows PostgreSQL group commit to amortize WAL flushes.
2. **5 → 10 workers (+14.6% speedup, peak at `1,228.4` TPS):**
   Scaling flattens as database write-path locks overtake network latency: `LWLock:WALWrite` more than doubles (`103` → `227` samples), `Lock:transactionid` rises (`34` → `55`), and buffer pin contention emerges (`BufferExclusive=24`, `BufferShared=11`).
3. **10 → 20 workers (-2.1% regression to `1,202.0` TPS):**
   Adding 20 workers saturates both the database and client-side coordination without increasing net throughput:
   - **WAL & XID serialization:** Every transaction performs two commits (`reserve()` autocommit + `execute()` commit). At 20 workers, `LWLock:WALWrite` jumps to `374` samples and `LWLock:XidGen` rises from `3` to `41` as sessions serialize on WAL buffers and transaction-ID assignment.
   - **Row-lock contention:** Across `128` accounts, `FOR NO KEY UPDATE` row locks on transfers/withdrawals/deposits collide frequently (`Lock:transactionid` jumps `55` → `144`, `Lock:tuple` `2` → `7`, `LWLock:MultiXactGen` `6` → `37`).
   - **Buffer contention, pool saturation, and CPU overhead:** `BufferExclusive` (`24` → `51`) and `BufferShared` (`11` → `44`) double as workers update the same hot index/heap pages, while `Timeout:SpinDelay=3` appears. Meanwhile, `connection_pool_limit=20` runs at 100% saturation on an `8`-core host, increasing context switching and `Client:ClientRead` (`47` → `73`) coordination overhead.

---

## `EXPLAIN (ANALYZE, BUFFERS)` observations (`docs/evidence/query-plans.txt`)

Captured after the 20-worker run (`47,500` rows in `bank_transaction`, `45,435` `SUCCESS`, `2,065` `REJECTED` in `failed_transaction`, `128` accounts for `C-BENCH`).

### 1. `failure_reasons` (`Planning: 12.900 ms`, `Execution: 22.884 ms`)

- **Scan types:** `Seq Scan` on `failed_transaction f` and `Seq Scan` on `bank_transaction t`, joined via `Hash Join` and grouped with `HashAggregate` + `Sort` (`quicksort Memory: 25kB`).
- **Estimated vs. actual rows:** `failed_transaction` estimated `2,065` vs. `2,065.00` actual; `bank_transaction` estimated `47,500` vs. `47,500.00` actual; `HashAggregate` estimated `2` groups vs. `1.00` actual (`ACCOUNT_NOT_FOUND`).
- **Buffer usage:** `Buffers: shared hit=740` (`700` from `bank_transaction`, `40` from `failed_transaction`), `0` disk reads (100% shared-buffer cache hit).

### 2. `daily_totals` (`Planning: 0.401 ms`, `Execution: 109.302 ms`)

- **Scan types:** `Seq Scan` on `bank_transaction` with filter `(completed_at >= ... AND completed_at < ... AND status = 'SUCCESS')`, followed by `Sort` (`quicksort Memory: 3311kB`) and `GroupAggregate`. Because the query window matches `45,435` of `47,500` rows (`95.7%`), the planner rightly chooses a `Seq Scan` over the partial index `transaction_success_day_idx`.
- **Estimated vs. actual rows:** `Seq Scan` estimated `45,417` vs. `45,435.00` actual (`Rows Removed by Filter: 2065`); `GroupAggregate` estimated `44,708` groups vs. `3.00` actual (1 UTC day × 3 operations), because the planner lacks multi-column correlation statistics on `((completed_at AT TIME ZONE 'UTC')::date, operation)`.
- **Buffer usage:** `Buffers: shared hit=703` (`700` on `bank_transaction`), `0` disk reads.

### 3. `customer_history` (`Planning: 1.474 ms`, `Execution: 495.724 ms`)

- **Scan types:** `CTE Scan` (`Seq Scan on account` for `C-BENCH`, `128` rows), two `Hash Join` branches (`Seq Scan on bank_transaction` joined on `source_account_id` and `destination_account_id`), `Append` + `HashAggregate` (deduplicating internal transfers), `Hash Join` back to `bank_transaction`, `Hash Left Join` to `failed_transaction`, and final `Sort`. Because `C-BENCH` owns all `128` accounts (`100%` selectivity), full sequential scans + hash joins beat index lookups.
- **Estimated vs. actual rows:** `Append` estimated `60,509` vs. `60,580.00` actual; `HashAggregate` estimated `60,509` vs. `45,435.00` actual (deduplicating `15,145` transfers present in both branches); final `Sort` estimated `60,509` vs. `45,435.00` actual.
- **Buffer usage:** `Buffers: shared hit=2145, temp read=439 written=440` (`Sort Method: external merge Disk: 3512kB`). The 45,435-row sort exceeds `work_mem`, spilling `3,512 kB` to temporary disk, whereas all table/hash reads hit shared buffers.
