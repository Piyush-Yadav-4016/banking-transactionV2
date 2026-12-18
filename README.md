# Banking Transaction Processing System

**Live Demo (Frontend UI):** [https://banking-transaction-v2.vercel.app/](https://banking-transaction-v2.vercel.app/)

A **Java 17** and **PostgreSQL** banking transaction processing engine with a lightweight **REST API**, a **React + Vite web UI**, **five SQL analytical reports**, a **50,000-request multi-worker Java benchmark**, and a **50,000-transaction Grafana k6 HTTP load test**.

It processes concurrent **deposits**, **withdrawals**, and **transfers** across `ATM`, `MOBILE`, `WEB`, and `BRANCH` channels while guaranteeing:
- **Zero lost updates or negative balances** via pessimistic `FOR NO KEY UPDATE` row locking in deterministic ascending account-ID order plus a database `CHECK (balance >= 0)` constraint.
- **Strict idempotency** via a unique `transaction_id` intake (`PENDING` → `SUCCESS` / `REJECTED` / `FAILED`), returning `REPLAY` for identical retries and `CONFLICT` (`DuplicateTransactionException`) for mismatched payloads under an existing ID.
- **Atomic rollback & recovery** using JDBC savepoints on balance-write failures and `UNRESOLVED` safe retry semantics on transport errors.
- **Full observability** via persistent `transaction_audit` / `failed_transaction` (`error_category`, `reason`) tables and structured SLF4J + Logback logs with masked account references.

---

## Step 1: Verify Prerequisites

Ensure the following tools are installed and available on your `PATH`:

| Tool | Required Version | Verification Command | Purpose |
| :--- | :--- | :--- | :--- |
| **Java JDK** | 17 or newer | `java -version` | Compile & run engine, API, and tests |
| **Apache Maven** | 3.9 or newer | `mvn -version` | Build, dependency management, test runner |
| **PostgreSQL** | 17 or newer (Docker **or** native) | `psql --version` / `docker --version` | Primary transactional & reporting database |
| **Node.js & npm** | 18 or newer | `node -v` / `npm -v` | Run the React + Vite frontend UI |
| **Grafana k6** | Optional (v2.x+) | `k6 version` | Run the 50,000-transaction HTTP load test |

> **First-build note:** Maven requires network access on the first run to download dependencies into your local `~/.m2` repository.

---

## Step 2: Set Up PostgreSQL Database

Use a dedicated, disposable PostgreSQL database (`banking`). Choose **Option A (Docker Compose)** or **Option B (Native PostgreSQL)**.

### Option A: Docker Compose

From the repository root (`banking-project/`):

**PowerShell**
```powershell
$env:BANK_DB_PASSWORD = 'choose-a-local-demo-password'
docker compose up -d --wait
```

**Bash**
```bash
export BANK_DB_PASSWORD='choose-a-local-demo-password'
docker compose up -d --wait
```

### Option B: Native PostgreSQL

1. Connect to PostgreSQL as a superuser (e.g., `postgres`) and create the `banking` role and database:
   ```sql
   CREATE USER banking WITH PASSWORD 'choose-a-local-demo-password';
   CREATE DATABASE banking OWNER banking;
   ```
2. Verify PostgreSQL is accepting connections:
   ```powershell
   pg_isready -h localhost -p 5432
   ```
3. Copy `.env.example` to `.env` in the project root and set your password (no terminal exports needed — `EnvConfig` loads `.env` automatically, and OS environment variables override `.env` if set):

   **PowerShell**
   ```powershell
   Copy-Item .env.example .env
   ```

   **Bash**
   ```bash
   cp .env.example .env
   ```

   Example `.env` contents:
   ```ini
   BANK_DB_URL=jdbc:postgresql://localhost:5432/banking
   BANK_DB_USER=banking
   BANK_DB_PASSWORD=choose-a-local-demo-password
   BANK_LOG_LEVEL=INFO
   BANK_API_PORT=8080

   BANK_TEST_URL=jdbc:postgresql://localhost:5432/banking
   BANK_TEST_USER=banking
   BANK_TEST_PASSWORD=choose-a-local-demo-password
   ```

### Environment Variables Reference

| Variable | Default / Requirement |
| :--- | :--- |
| `BANK_DB_URL` | `jdbc:postgresql://localhost:5432/banking` |
| `BANK_DB_USER` | `banking` |
| `BANK_DB_PASSWORD` | **Required** — password for `BANK_DB_USER` |
| `BANK_LOG_LEVEL` | `INFO` (keep fixed across benchmark comparisons) |
| `BANK_API_PORT` | `8080` (optional override for `server` mode) |
| `BANK_TEST_URL` | Required for `mvn -Ppostgres test` (e.g. `jdbc:postgresql://localhost:5432/banking`) |
| `BANK_TEST_USER` | `banking` (for `mvn -Ppostgres test`) |
| `BANK_TEST_PASSWORD` | Required for `mvn -Ppostgres test` |

---

## Step 3: Compile & Run Unit Tests

Run the DB-free unit test suite (`EnvConfigTest`, `JsonTest`, `RequestTest`, `TransactionServiceUnitTest` using an in-memory fake repository — 12 tests, no database or Docker required):

```powershell
mvn clean test
```

Expected result: `Tests run: 12, Failures: 0, Errors: 0, Skipped: 0`.

---

## Step 4: Initialize Schema & Seed Data (`init`)

Initialize the five normalized PostgreSQL tables (`customer`, `account`, `bank_transaction`, `transaction_audit`, `failed_transaction`) and seed the demo accounts in the `public` schema:

**PowerShell**
```powershell
mvn compile exec:java "-Dexec.args=init"
```

**Bash**
```bash
mvn compile exec:java -Dexec.args=init
```

`init` is idempotent: re-running it preserves existing balances and transaction records while ensuring schema columns and seed rows exist.

**Seeded Demo Accounts:**
| Account ID | Customer ID | Contact | Opening Balance (INR) | Active |
| :--- | :--- | :--- | ---: | :---: |
| `ACC-A` | `C-DEMO-1` | `demo1@bank.local` | `10,000.00` | `true` |
| `ACC-B` | `C-DEMO-2` | `demo2@bank.local` | `2,000.00` | `true` |
| `ACC-INACTIVE` | `C-DEMO-1` | `demo1@bank.local` | `500.00` | `false` |

---

## Step 5: Run PostgreSQL Integration & Concurrency Tests

Run the full JUnit 5 suite (`mvn -Ppostgres test`). `BankingPostgresTest` automatically starts a PostgreSQL 17 container via **Testcontainers** if Docker is running, or falls back to `BANK_TEST_*` from `.env` (creating and dropping a fresh scratch schema `bank_<uuid>` per test):

```powershell
mvn -Ppostgres test
```

Expected result: `Tests run: 28, Failures: 0, Errors: 0, Skipped: 0` (`16` PostgreSQL integration tests + `12` unit tests).

**Verified invariants in `BankingPostgresTest`:**
1. **Mandatory Withdrawal Race (20 iterations):** Two threads simultaneously withdraw `₹7,000` and `₹5,000` from `ACC-A` (`₹10,000`). Exactly one succeeds (`SUCCESS`), the other is rejected (`REJECTED` / `BUSINESS_RULE` / `INSUFFICIENT_BALANCE`), and the final balance is `₹3,000` or `₹5,000` (never negative).
2. **20-Thread Deadlock Stress Test (10 seconds):** 20 threads execute random transfers across 8 accounts concurrently and assert total balance conservation with zero deadlocks or negative balances.
3. **Simultaneous Duplicate Storm (8 threads):** Eight threads submit the identical `REPEAT` deposit simultaneously; 1 commits (`SUCCESS`), 7 return `REPLAY`, and money is credited only once.
4. **Payload Conflict (`DuplicateTransactionException`):** Reusing an existing `transaction_id` with a different amount returns `CONFLICT` (`IDEMPOTENCY` / `DUPLICATE_ID_CONFLICT`) with zero balance change.
5. **Mid-Transfer Failure & Savepoint Rollback:** Injected failure and PostgreSQL numeric overflow after debit roll back to the savepoint, leaving both accounts unchanged and recording `FAILED` + `failed_transaction` (`TECHNICAL`, `error_category`, `reason`).
6. **Audit Failure Recovery & Cleanup Job:** Simulates `UNRESOLVED` → retry recovery and verifies `PendingTransactionCleanupJob` resolves stale `PENDING` transactions.
7. **All 5 SQL Reports & REST API Endpoints:** Verifies `top_accounts`, `failure_reasons`, `daily_totals`, `above_threshold`, `customer_history`, PDF sample JSON (`transactionId`, `type`, `sourceAccount`, `destinationAccount`, `amount`), customer/account management, `/api/metrics`, and `/api/reset`.

---

## Step 6: Run the Repeatable CLI Concurrency Demo (`demo`)

Run the self-contained demo (creates and drops a scratch schema) and capture structured Logback logs to `demo.log`:

**PowerShell**
```powershell
cmd /c "mvn compile exec:java -Dexec.args=demo 2> demo.log"
```

**Bash**
```bash
mvn compile exec:java -Dexec.args=demo 2> demo.log
```

**What `demo` demonstrates:**
1. Deposits `₹100` into `ACC-B` (`DEMO-DEP` → `SUCCESS`) and immediately retries (`DEMO-DEP` → `REPLAY`).
2. Races two worker threads withdrawing `₹7,000` (`DEMO-7000`) and `₹5,000` (`DEMO-5000`) from `ACC-A` (`₹10,000` opening balance) — one succeeds, one is `REJECTED` (`INSUFFICIENT_BALANCE`).
3. Transfers `₹50` from `ACC-B` to `ACC-A` (`DEMO-TRANSFER` → `SUCCESS`).
4. Prints final balances (`ACC-A=3050.00`, `ACC-B=2050.00`, `ACC-INACTIVE=500.00`) and writes structured logs to `demo.log`.

---

## Step 7: Demonstrate Individual CLI Transactions (`submit`)

Submit transactions directly from the CLI. Use `-` for an unused source/destination account. Valid channels are `ATM`, `MOBILE`, `WEB`, `BRANCH`.

```powershell
# 1. Deposit ₹125.50 into ACC-A
mvn compile exec:java "-Dexec.args=submit MY-DEMO-1 DEPOSIT - ACC-A 125.50 MOBILE"

# 2. Withdraw ₹50.00 from ACC-A
mvn compile exec:java "-Dexec.args=submit MY-DEMO-2 WITHDRAWAL ACC-A - 50.00 ATM"

# 3. Transfer ₹200.00 from ACC-A to ACC-B
mvn compile exec:java "-Dexec.args=submit MY-DEMO-3 TRANSFER ACC-A ACC-B 200.00 WEB"

# 4. Exact Replay (same ID + normalized payload -> REPLAY, no balance change)
mvn compile exec:java "-Dexec.args=submit MY-DEMO-3 TRANSFER ACC-A ACC-B 200 WEB"

# 5. Payload Conflict (same ID + different amount -> CONFLICT, no balance change)
mvn compile exec:java "-Dexec.args=submit MY-DEMO-3 TRANSFER ACC-A ACC-B 999 WEB"

# 6. Business Rejection (inactive account -> REJECTED: INACTIVE_ACCOUNT)
mvn compile exec:java "-Dexec.args=submit MY-DEMO-4 DEPOSIT - ACC-INACTIVE 50.00 BRANCH"
```

---

## Step 8: Run the 5 SQL Reports & `EXPLAIN (ANALYZE, BUFFERS)` Plans

Run all five SQL reports or capture PostgreSQL execution plans (`until` date is exclusive):

```powershell
# Run all 5 SQL reports for customer C-DEMO-1
mvn compile exec:java "-Dexec.args=reports C-DEMO-1 2026-01-01 2030-01-01 0"

# Run EXPLAIN (ANALYZE, BUFFERS) for customer_history, daily_totals, and failure_reasons
mvn compile exec:java "-Dexec.args=plans C-DEMO-1 2026-01-01 2030-01-01 0"
```

| Report Name | Purpose |
| :--- | :--- |
| `top_accounts` | Top 10 accounts by committed `SUCCESS` transaction volume (counting both transfer sides) |
| `failure_reasons` | Failed/rejected transactions grouped by `status` and `reason` |
| `daily_totals` | Daily (`UTC`) transaction count and total amount by operation type |
| `above_threshold` | Accounts with strictly more than `N` successful transactions |
| `customer_history` | Deduplicated transaction history across all accounts owned by a customer |

---

## Step 9: Run the Full-Stack Web UI (REST API + React Frontend)

1. **Terminal 1 — Start the Java REST API** (default port `8080`):
   ```powershell
   mvn compile exec:java "-Dexec.args=server 8080"
   ```
   Verify health at `http://localhost:8080/api/health`.

2. **Terminal 2 — Install & Launch the React + Vite Frontend** (`frontend/` proxies `/api/*` to `http://localhost:8080`):
   ```powershell
   cd frontend
   npm install
   npm run dev
   ```

3. **Open `http://localhost:5173`** in your browser to demonstrate:
   - Live account balances and status (`ACC-A`, `ACC-B`, `ACC-INACTIVE`) with a **Reset Demo Data** button
   - Submitting deposits, withdrawals, transfers, replays, and conflicts (with automatic new Transaction IDs after each submission)
   - Running the **2-thread withdrawal race**, **8-thread duplicate storm**, and **opposite-direction transfers** via `POST /api/transactions/batch`
   - Inspecting `bank_transaction` (including `errorCategory`) and `transaction_audit` tables
   - Running all five SQL reports and `EXPLAIN (ANALYZE, BUFFERS)` query plans

### REST API Endpoints (`ApiServer`)

| Method & Path | Description |
| :--- | :--- |
| `GET /api/health` | Database connectivity, schema initialization status, account/transaction counts |
| `POST /api/init` | Idempotently initialize schema and seed accounts |
| `POST /api/reset` | Reset database to clean seeded demo accounts |
| `GET/POST /api/customers` | List or create/update customers |
| `GET/POST /api/accounts` | List accounts or open a new account |
| `POST /api/accounts/status` | Activate or deactivate an account (`accountId`, `active`) |
| `GET /api/transactions?limit=50` | Recent transactions joined with `failed_transaction` (`errorCategory`, `reason`) |
| `POST /api/transactions` | Submit a transaction using PDF JSON (`transactionId`, `type`, `sourceAccount`, `destinationAccount`, `amount`, optional `channel`) or legacy keys |
| `POST /api/transactions/batch` | Run up to 100 concurrent transactions behind a `CountDownLatch` barrier (`workers` 1–20) |
| `GET /api/audits?limit=50` | Recent `transaction_audit` rows |
| `GET /api/reports?customer=...&from=...&until=...&threshold=...` | Execute all 5 SQL reports |
| `GET /api/plans?customer=...&from=...&until=...&threshold=...` | Execute `EXPLAIN (ANALYZE, BUFFERS)` for `customer_history`, `daily_totals`, `failure_reasons` |
| `GET /api/metrics` | Micrometer transaction counters and latency timer snapshot |

---

## Step 10: Run the 50,000-Transaction Java Benchmark (1, 5, 10, 20 Workers)

Execute the built-in benchmark against the exact same 50,000-request workload across **1, 5, 10, and 20 workers** (each in a fresh scratch schema with 128 accounts and HikariCP pool size 20):

```powershell
mvn compile exec:java "-Dexec.args=benchmark 50000 benchmark-results"
```

**Generated artifacts in `benchmark-results/`:**
| File | Contents |
| :--- | :--- |
| `benchmark-results/results.csv` | Elapsed time, resolved TPS, committed TPS, outcome counts, balance reconciliation deltas, and sampled PostgreSQL wait events |
| `benchmark-results/environment.txt` | Java version, PostgreSQL version, OS, CPU count, pool limit, seed, and sampler settings |
| `benchmark-results/query-plans.txt` | `EXPLAIN (ANALYZE, BUFFERS)` output for `failure_reasons`, `daily_totals`, and `customer_history` after the 20-worker run |

See [docs/evidence.md](docs/evidence.md) and the committed artifacts in [docs/evidence/](docs/evidence/) (`results.csv`, `environment.txt`, `query-plans.txt`, `demo.log`) for the recorded 1/5/10/20 worker comparison table, bottleneck analysis, and `EXPLAIN (ANALYZE, BUFFERS)` observations.

---

## Step 11: Run the 50,000-Transaction Grafana k6 HTTP Load Test

To load-test the REST API (`POST /api/transactions`) with **Grafana k6** (`20` VUs, `50,000` shared iterations):

1. Ensure `init` has been run and start the API server in Terminal 1:
   ```powershell
   mvn compile exec:java "-Dexec.args=server 8080" 2> load-test/server.log
   ```
2. Run k6 in Terminal 2:
   ```powershell
   k6 run --summary-export=load-test/k6-summary.json load-test/k6-50k-transactions.js
   ```

See [docs/k6-load-test-report.md](docs/k6-load-test-report.md) for the recorded 50,000-transaction k6 results (`220.88 req/s`, `100%` checks passed, `0%` transport errors), balance reconciliation, captured logs, and ER diagrams.

---

## Step 12: Repository Guide

| Location | Purpose |
| :--- | :--- |
| `src/main/java/dev/bankdemo/` | `Main`, `EnvConfig`, `Batch`, `Benchmark`, `Json` |
| `src/main/java/dev/bankdemo/controller/` | `ApiServer` (REST endpoints, PDF JSON mapping, health, reset, metrics) |
| `src/main/java/dev/bankdemo/service/` | `TransactionService`, `TransactionMetrics` (Micrometer), `PendingTransactionCleanupJob` |
| `src/main/java/dev/bankdemo/repository/` | `TransactionRepository`, `JdbcTransactionRepository`, `Database`, `Reports` |
| `src/main/java/dev/bankdemo/exception/` | `BankingException`, `InvalidTransactionException`, `AccountNotFoundException`, `InsufficientBalanceException`, `DuplicateTransactionException`, `TechnicalTransactionException` |
| `src/main/java/dev/bankdemo/model/` | `Request`, `Result`, `Account`, `Customer`, `Transaction`, `ErrorCategory` |
| `.env.example` | Template for local `.env` configuration (`.env` is gitignored) |
| `src/main/resources/db/` | `schema.sql` (5 normalized tables, constraints, indexes), `seed.sql`, `reports.sql` (5 SQL reports) |
| `src/main/resources/logback.xml` | Structured key-value SLF4J/Logback logging configuration |
| `src/test/java/dev/bankdemo/` | `EnvConfigTest`, `JsonTest`, `RequestTest`, `TransactionServiceUnitTest`, `BankingPostgresTest` |
| `docs/evidence/` | Committed benchmark outputs (`results.csv`, `environment.txt`, `query-plans.txt`, `demo.log`) |
| `frontend/` | React + Vite web application |
| `load-test/` | `k6-50k-transactions.js` and `k6-summary.json` |
| [docs/design.md](docs/design.md) | System architecture, ER diagram, transaction boundary, locking justification, and consistency rules |
| [docs/evidence.md](docs/evidence.md) | Demo logs, 1/5/10/20 benchmark comparison, bottleneck analysis, and `EXPLAIN (ANALYZE, BUFFERS)` observations |
| [docs/k6-load-test-report.md](docs/k6-load-test-report.md) | 50,000-transaction Grafana k6 HTTP load test report with logs and ER diagrams |
