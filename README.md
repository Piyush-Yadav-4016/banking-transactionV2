# Banking Transaction Processing System

A Java 17 and PostgreSQL assignment project that processes concurrent deposits, withdrawals and transfers using synthetic accounts. The CLI includes a repeatable demo, five SQL reports and a 50,000-request benchmark.

## Prerequisites

- Java 17 or newer and Maven 3.9 or newer
- PostgreSQL 17 for the documented setup, with a disposable database and a role that can create schemas
- Docker with Compose if you want the included PostgreSQL setup. A native PostgreSQL installation works too.

Check that `java -version` and `mvn -version` point to the intended JDK. Maven needs access to its dependency repository on the first build.

## Start PostgreSQL

From the directory containing `pom.xml`, set a password for the local demo database. This same value is used by Compose and by the Java CLI.

**PowerShell**

```powershell
$env:BANK_DB_PASSWORD = 'choose-a-local-demo-password'
docker compose up -d --wait
mvn test
mvn compile exec:java "-Dexec.args=init"
mvn compile exec:java "-Dexec.args=demo"
```

**Bash**

```bash
export BANK_DB_PASSWORD='choose-a-local-demo-password'
docker compose up -d --wait
mvn test
mvn compile exec:java -Dexec.args=init
mvn compile exec:java -Dexec.args=demo
```

For a native PostgreSQL setup, create a login role and give it a disposable database it owns, then set the connection variables below. Run the Maven commands without the Compose command.

| Environment variable | Default or requirement |
| --- | --- |
| `BANK_DB_URL` | `jdbc:postgresql://localhost:5432/banking` |
| `BANK_DB_USER` | `banking` |
| `BANK_DB_PASSWORD` | Set to the actual local database password |
| `BANK_LOG_LEVEL` | `INFO`. Choose one level and keep it fixed across benchmark comparisons. |

`init` creates tables in the configured database’s `public` schema and adds demo accounts if absent. Running it again preserves existing balances and IDs. `demo` creates and removes a scratch schema on each invocation. Use a dedicated database for the assignment.

## Try the CLI

The seed includes `ACC-A` (₹10,000), `ACC-B` (₹2,000) and `ACC-INACTIVE` (₹500). Use `-` for an unused account argument. Channels are `ATM`, `MOBILE`, `WEB` and `BRANCH`.

The examples use PowerShell quoting and also work in Bash.

```text
mvn compile exec:java "-Dexec.args=submit MY-DEMO-1 DEPOSIT - ACC-A 125.50 MOBILE"
mvn compile exec:java "-Dexec.args=submit MY-DEMO-2 WITHDRAWAL ACC-A - 50.00 ATM"
mvn compile exec:java "-Dexec.args=submit MY-DEMO-3 TRANSFER ACC-A ACC-B 200.00 WEB"
mvn compile exec:java "-Dexec.args=submit MY-DEMO-3 TRANSFER ACC-A ACC-B 200 WEB"
mvn compile exec:java "-Dexec.args=reports C-DEMO-1 2026-01-01 2030-01-01 0"
mvn compile exec:java "-Dexec.args=plans C-DEMO-1 2026-01-01 2030-01-01 0"
```

Adjust report dates to include your test transactions. The end date is exclusive. Reusing an ID with the same normalized request returns `REPLAY` with the canonical outcome. A different operation, account, amount or channel under that ID returns `CONFLICT`. If the CLI reports an unresolved outcome after a connection error, resubmit the exact request under its original ID.

## Run the backend API and frontend UI

Start the Java REST API against your PostgreSQL database (defaults to port `8080`, or pass a custom port / `BANK_API_PORT`):

```powershell
$env:BANK_DB_PASSWORD = 'your-postgres-password'
mvn compile exec:java "-Dexec.args=server 8080"
```

In a second terminal, install and launch the separate Vite + React frontend (`frontend/` proxies `/api/*` to `http://localhost:8080`):

```powershell
cd frontend
npm install
npm run dev
```

Open `http://localhost:5173` to submit transactions, test idempotent replays/conflicts, run the 2-thread withdrawal race and 8-thread duplicate storm, inspect `bank_transaction` / `transaction_audit` rows, and run the five SQL reports and `EXPLAIN (ANALYZE, BUFFERS)` plans.

## Run the tests

`mvn test` runs request validation and reproducible-workload checks. To also run the JDBC integration and concurrency tests, point the test profile at a disposable PostgreSQL database. Each integration test uses a fresh scratch schema and removes it afterward.

**PowerShell**

```powershell
$env:BANK_TEST_URL = 'jdbc:postgresql://localhost:5432/banking'
$env:BANK_TEST_USER = 'banking'
$env:BANK_TEST_PASSWORD = $env:BANK_DB_PASSWORD
mvn -Ppostgres test
```

**Bash**

```bash
export BANK_TEST_URL='jdbc:postgresql://localhost:5432/banking'
export BANK_TEST_USER='banking'
export BANK_TEST_PASSWORD="$BANK_DB_PASSWORD"
mvn -Ppostgres test
```

The suite asserts the two competing withdrawals 20 times, races eight simultaneous duplicate deposits, tests a failure after a transfer debit, and exercises a PostgreSQL numeric error that aborts a statement before the service rolls it back to a savepoint. It also checks rejected replays, opposite-direction transfers, recovery from a pending intake, exact balances, and all five SQL report paths.

## Collect benchmark and demo evidence

```powershell
mvn compile exec:java "-Dexec.args=demo" 2> demo.log
mvn compile exec:java "-Dexec.args=benchmark 50000 benchmark-results"
```

The benchmark runs one fixed workload with **1, 5, 10 and 20 workers**, restoring the same starting conditions with a fresh scratch schema each time. It writes:

| File | Contents |
| --- | --- |
| `benchmark-results/results.csv` | Elapsed time, resolved TPS, committed-success TPS, outcomes, reconciliation checks and sampled database waits |
| `benchmark-results/environment.txt` | JDK, PostgreSQL, runtime and workload settings |
| `benchmark-results/query-plans.txt` | `EXPLAIN (ANALYZE, BUFFERS)` for three reports after the 20-worker run |

The run verifies balances against successful transaction history and fails if expected counts, persistence or reconciliation checks are off. Keep measured output plus a short interpretation. See [Evidence guide](docs/evidence.md) for what to compare and which logs to capture.

## Repository guide

| Location | Purpose |
| --- | --- |
| `src/main/java/dev/bankdemo/` | CLI, transaction logic, JDBC storage, worker pool and benchmark |
| `src/main/resources/db/` | Schema, seed data and five reporting queries |
| `src/test/java/dev/bankdemo/` | Unit and PostgreSQL integration tests |
| [Design note](docs/design.md) | Architecture, relationships, consistency rules and report definitions |
| [Evidence guide](docs/evidence.md) | Demo order, log format and benchmark interpretation |

This project uses INR with two fractional digits and a nonnegative-balance rule. Account provisioning uses the seed script. The CLI accepts one transaction at a time or runs the built-in workload.
