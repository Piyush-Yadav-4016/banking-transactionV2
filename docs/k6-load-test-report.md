# Grafana k6 Load Test Report — 50,000 Banking Transactions

## 1. Executive Summary

A **50,000-transaction** load test was executed using **Grafana k6 v2.4.0** against the Banking Transaction Processing System REST API (`POST /api/transactions`) backed by **Java 17** (`ApiServer`, 16 HTTP worker threads, HikariCP pool size 20) and **PostgreSQL 19**.

- **Total Transactions Executed:** `50,000` (`50,001` total HTTP requests including `setup()` health check)
- **Total Duration:** `3m 46.4s` (`226.4s`)
- **Throughput:** `220.88 req/s` (`203.21` committed `SUCCESS`/s, `11.04` `REPLAY`/s, `6.63` `REJECTED`/s)
- **Check Pass Rate:** `100.00%` (`100,002 / 100,002` checks passed)
- **Transport / Unexpected Failures:** `0.00%` (`0 / 50,001`)
- **Balance Reconciliation:** **100% exact** across all accounts (`ACC-A`, `ACC-B`, `ACC-INACTIVE`)
- **Application Logs Captured:** `50,000` structured Logback lines in `load-test/server.log`

---

## 2. Test Environment & Configuration

| Component | Configuration |
| :--- | :--- |
| **Load Generator** | Grafana `k6.exe v2.4.0` (`go1.26.11`, `windows/amd64`) |
| **k6 Script** | [`load-test/k6-50k-transactions.js`](../load-test/k6-50k-transactions.js) |
| **Executor** | `shared-iterations` (`20` VUs, `50,000` iterations, `maxDuration: 20m`) |
| **Target API** | `http://localhost:8080/api/transactions` (`dev.bankdemo.controller.ApiServer`) |
| **JVM Runtime** | OpenJDK 17.0.21 (`Amazon Corretto 17.0.21.0.10`, 64-Bit Server VM) |
| **HTTP Server Pool** | `Executors.newFixedThreadPool(16)` |
| **DB Connection Pool** | HikariCP `5.1.0` (`maximumPoolSize=20`, `TRANSACTION_READ_COMMITTED`) |
| **Database** | PostgreSQL `19.0` on `localhost:5432` (database `banking`, schema `public`) |

### Workload Mix

Each VU executed iterations from a deterministic mix:
- **Deposits (`DEPOSIT`):** ~40% of normal traffic to `ACC-A` and `ACC-B` (`₹1.00` – `₹150.00`)
- **Withdrawals (`WITHDRAWAL`):** ~30% of normal traffic from `ACC-A` and `ACC-B` (`₹1.00` – `₹25.00`)
- **Transfers (`TRANSFER`):** ~30% of normal traffic alternating `ACC-A ↔ ACC-B` (`₹1.00` – `₹40.00`)
- **Idempotent Replays (`REPLAY`):** Every 20th request per VU re-sent its exact prior payload (`2,499` replays)
- **Expected Rejections (`REJECTED`):** Every 25th request tested `ACC-INACTIVE` deposits (`INACTIVE_ACCOUNT`) or `₹9,999,999.00` withdrawals (`INSUFFICIENT_BALANCE`) (`1,500` rejections)

---

## 3. System Architecture & Request Flow

```mermaid
flowchart LR
    K6["Grafana k6<br/>(20 VUs, 50,000 iters)"] -->|POST /api/transactions| API["ApiServer<br/>(16 HTTP Threads)"]
    API --> SVC["TransactionService<br/>(Idempotency & Locks)"]
    SVC --> HIKARI["HikariCP Pool<br/>(max 20 connections)"]
    HIKARI -->|JDBC Read Committed| PG["PostgreSQL 19<br/>(public schema)"]
    SVC -->|SLF4J / Logback| LOGS["Structured Logs<br/>(load-test/server.log)"]
```

---

## 4. Entity-Relationship (ER) Diagrams

The PostgreSQL schema ([`src/main/resources/db/schema.sql`](../src/main/resources/db/schema.sql)) enforces financial integrity, idempotency, and auditability across five tables.

### 4.1 Full Schema ER Diagram

```mermaid
erDiagram
    CUSTOMER {
        varchar(64) customer_id PK
        text name
        text contact
    }

    ACCOUNT {
        varchar(64) account_id PK "COLLATE C"
        varchar(64) customer_id FK
        numeric(19_2) balance "CHECK balance >= 0"
        boolean active
    }

    BANK_TRANSACTION {
        varchar(64) transaction_id PK
        text operation "DEPOSIT | WITHDRAWAL | TRANSFER"
        text source_request
        text destination_request
        text amount_request
        text channel "ATM | MOBILE | WEB | BRANCH"
        varchar(64) source_account_id FK "COLLATE C"
        varchar(64) destination_account_id FK "COLLATE C"
        numeric(19_2) amount
        text status "PENDING | SUCCESS | REJECTED | FAILED"
        timestamptz created_at
        timestamptz completed_at
    }

    TRANSACTION_AUDIT {
        bigint audit_id PK "GENERATED ALWAYS AS IDENTITY"
        varchar(64) transaction_id FK
        uuid correlation_id UK
        timestamptz happened_at
        text operation
        text worker
        text outcome "SUCCESS | REJECTED | FAILED | REPLAY | CONFLICT"
        text reason
        bigint elapsed_ms "CHECK elapsed_ms >= 0"
    }

    FAILED_TRANSACTION {
        varchar(64) transaction_id PK, FK
        text error_category
        text reason
        timestamptz recorded_at
    }

    CUSTOMER ||--o{ ACCOUNT : "owns"
    ACCOUNT o|--o{ BANK_TRANSACTION : "source_account_id"
    ACCOUNT o|--o{ BANK_TRANSACTION : "destination_account_id"
    BANK_TRANSACTION o|--o{ TRANSACTION_AUDIT : "audited_by"
    BANK_TRANSACTION ||--o| FAILED_TRANSACTION : "failure_detail"
```

### 4.2 Indexes & Integrity Constraints

| Table | Key Indexes & Constraints |
| :--- | :--- |
| `account` | `account_customer_idx` on `(customer_id)`; `CHECK (balance >= 0 AND balance != 'NaN'::numeric)` |
| `bank_transaction` | `transaction_source_history_idx` on `(source_account_id, completed_at DESC)`; `transaction_destination_history_idx` on `(destination_account_id, completed_at DESC)`; partial index `transaction_success_day_idx` on `(completed_at) WHERE status = 'SUCCESS'` |
| `transaction_audit` | `audit_transaction_idx` on `(transaction_id)`; `UNIQUE(correlation_id)` |
| `failed_transaction` | Primary key & foreign key on `transaction_id` referencing `bank_transaction(transaction_id)` |

---

## 5. Grafana k6 Load Test Results

Raw summary metrics exported to [`load-test/k6-summary.json`](../load-test/k6-summary.json).

### 5.1 Transaction Outcomes

| Metric | Count | Rate (/s) | Share |
| :--- | ---: | ---: | ---: |
| `tx_outcome_success` | `46,001` | `203.21/s` | `92.00%` |
| `tx_outcome_replay` | `2,499` | `11.04/s` | `5.00%` |
| `tx_outcome_rejected` | `1,500` | `6.63/s` | `3.00%` |
| `tx_outcome_conflict` | `0` | `0.00/s` | `0.00%` |
| `tx_outcome_failed` | `0` | `0.00/s` | `0.00%` |
| **Total Iterations** | **`50,000`** | **`220.87/s`** | **`100.00%`** |

### 5.2 Latency & Network Metrics

| Metric | avg | min | med | p(90) | p(95) | max |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `http_req_duration` | `89.96 ms` | `4.00 ms` | `30.81 ms` | `226.75 ms` | `368.51 ms` | `3,009.73 ms` |
| `http_req_waiting` | `89.47 ms` | `3.77 ms` | `30.35 ms` | `226.34 ms` | `367.87 ms` | `3,009.73 ms` |
| `http_req_sending` | `0.08 ms` | `0.00 ms` | `0.00 ms` | `0.51 ms` | `0.52 ms` | `65.85 ms` |
| `http_req_receiving` | `0.41 ms` | `0.00 ms` | `0.33 ms` | `1.00 ms` | `1.09 ms` | `178.80 ms` |
| `iteration_duration` | `90.48 ms` | `4.00 ms` | `31.33 ms` | `227.48 ms` | `369.45 ms` | `3,009.73 ms` |

- **Data Sent:** `13,263,061` bytes (~`13.26 MB`, `58.59 kB/s`)
- **Data Received:** `19,910,944` bytes (~`19.91 MB`, `87.96 kB/s`)
- **Thresholds:**
  - `checks` (`rate>0.99`): **PASSED** (`100.00%`, `100,002` passed / `0` failed)
  - `http_req_failed` (`rate<0.01`): **PASSED** (`0.00%`, `0` failed / `50,001` requests)

---

## 6. Database Verification & Balance Reconciliation

### 6.1 Post-Test Row Counts

Before the k6 run, the database held `3` baseline transactions (`6` audit rows, `0` failed rows). After the 50,000-transaction k6 run:

| Table | Breakdown | Total Rows |
| :--- | :--- | ---: |
| `bank_transaction` | `SUCCESS`: `46,004` (`20,003` DEPOSIT, `12,001` TRANSFER, `14,000` WITHDRAWAL)<br/>`REJECTED`: `1,500` (`1,000` DEPOSIT, `500` WITHDRAWAL) | `47,504` |
| `transaction_audit` | `SUCCESS`: `46,004`, `REPLAY`: `2,501`, `REJECTED`: `1,500`, `CONFLICT`: `1` | `50,006` |
| `failed_transaction` | `1,500` rejection records | `1,500` |

> Note: `47,501` new canonical rows in `bank_transaction` + `2,499` idempotent `REPLAY` hits = `50,000` k6 transactions, with `50,000` new rows in `transaction_audit`.

### 6.2 Balance Reconciliation

Verified directly in PostgreSQL against seed opening balances plus all committed `SUCCESS` credits minus committed `SUCCESS` debits:

| Account ID | Customer ID | Active | Current Balance (INR) | Expected Balance (INR) | Delta |
| :--- | :--- | :---: | ---: | ---: | ---: |
| `ACC-A` | `C-DEMO-1` | `true` | `654,520.00` | `654,520.00` | `0.00` |
| `ACC-B` | `C-DEMO-2` | `true` | `706,436.00` | `706,436.00` | `0.00` |
| `ACC-INACTIVE` | `C-DEMO-1` | `false` | `500.00` | `500.00` | `0.00` |

---

## 7. Captured Logs

### 7.1 Grafana k6 CLI Output (`load-test/k6-output.log`)

```text
         /\      Grafana   /‾‾/  
    /\  /  \     |\  __   /  /   
   /  \/    \    | |/ /  /   ‾‾\ 
  /          \   |   (  |  (‾)  |
 / __________ \  |_|\_\  \_____/ 

     execution: local
        script: load-test/k6-50k-transactions.js
        output: -

     scenarios: (100.00%) 1 scenario, 20 max VUs, 20m30s max duration (incl. graceful stop):
              * transactions_50k: 50000 iterations shared among 20 VUs (maxDuration: 20m0s, gracefulStop: 30s)

  █ THRESHOLDS 

    checks
    ✓ 'rate>0.99' rate=100.00%

    http_req_failed
    ✓ 'rate<0.01' rate=0.00%

  █ TOTAL RESULTS 

    checks_total.......: 100002  441.752874/s
    checks_succeeded...: 100.00% 100002 out of 100002
    checks_failed......: 0.00%   0 out of 100002

    ✓ health endpoint returns 200
    ✓ database is initialized
    ✓ valid API status (200/409/422)
    ✓ has outcome field

    CUSTOM
    tx_http_duration_ms............: avg=89.96ms min=4ms med=30.8ms  max=3s p(90)=226.75ms p(95)=368.51ms
    tx_outcome_rejected............: 1500  6.626161/s
    tx_outcome_replay..............: 2499  11.039184/s
    tx_outcome_success.............: 46001 203.206676/s

    HTTP
    http_req_duration..............: avg=89.96ms min=4ms med=30.8ms  max=3s p(90)=226.75ms p(95)=368.51ms
      { expected_response:true }...: avg=89.96ms min=4ms med=30.8ms  max=3s p(90)=226.75ms p(95)=368.51ms
    http_req_failed................: 0.00% 0 out of 50001
    http_reqs......................: 50001 220.876437/s

    EXECUTION
    iteration_duration.............: avg=90.48ms min=4ms med=31.32ms max=3s p(90)=227.48ms p(95)=369.44ms
    iterations.....................: 50000 220.87202/s
    vus............................: 20    min=20         max=20
    vus_max........................: 20    min=20         max=20

    NETWORK
    data_received..................: 20 MB 88 kB/s
    data_sent......................: 13 MB 59 kB/s

running (03m46.4s), 00/20 VUs, 50000 complete and 0 interrupted iterations
transactions_50k ✓ [ 100% ] 20 VUs  03m46.3s/20m0s  50000/50000 shared iters
```

### 7.2 Java Server Structured Logs (`load-test/server.log` — 50,000 lines)

**Initial transactions (`SUCCESS`):**
```text
timestamp=2026-12-16T11:22:48.536Z level=INFO thread=pool-1-thread-7 logger=d.bankdemo.transactions tx_id=K6-1797420168409-7 correlation=decc1bd2-ece4-4381-9764-b951013d4323 source=***-B destination=***-A operation=TRANSFER outcome=SUCCESS canonical=SUCCESS duration_ms=78 error_category=null
timestamp=2026-12-16T11:22:48.543Z level=INFO thread=pool-1-thread-9 logger=d.bankdemo.transactions tx_id=K6-1797420168409-9 correlation=9abd2b16-b361-462d-b445-854d92474ba7 source=***-B destination=***-A operation=TRANSFER outcome=SUCCESS canonical=SUCCESS duration_ms=85 error_category=null
timestamp=2026-12-16T11:22:48.551Z level=INFO thread=pool-1-thread-11 logger=d.bankdemo.transactions tx_id=K6-1797420168409-5 correlation=e21c0cac-5434-4ee8-a223-9ce46dae79a3 source=***-B destination=- operation=WITHDRAWAL outcome=SUCCESS canonical=SUCCESS duration_ms=94 error_category=null
timestamp=2026-12-16T11:22:48.559Z level=INFO thread=pool-1-thread-10 logger=d.bankdemo.transactions tx_id=K6-1797420168409-4 correlation=a5ede050-1418-496e-9ab4-f64ac203d5f6 source=***-A destination=- operation=WITHDRAWAL outcome=SUCCESS canonical=SUCCESS duration_ms=102 error_category=null
timestamp=2026-12-16T11:22:48.566Z level=INFO thread=pool-1-thread-6 logger=d.bankdemo.transactions tx_id=K6-1797420168409-3 correlation=7314fa54-b542-4ce5-9958-0cda54341e09 source=- destination=***-B operation=DEPOSIT outcome=SUCCESS canonical=SUCCESS duration_ms=108 error_category=null
```

**Idempotent replays (`REPLAY`):**
```text
timestamp=2026-12-16T11:22:48.687Z level=INFO thread=pool-1-thread-4 logger=d.bankdemo.transactions tx_id=K6-1797420168409-12 correlation=7d39ab13-e914-460c-b644-71b411978e71 source=- destination=***-A operation=DEPOSIT outcome=REPLAY canonical=SUCCESS duration_ms=37 error_category=null
timestamp=2026-12-16T11:22:48.747Z level=INFO thread=pool-1-thread-2 logger=d.bankdemo.transactions tx_id=K6-1797420168409-47 correlation=2406303d-7334-49d2-9044-98b8ebb6b7fd source=***-B destination=***-A operation=TRANSFER outcome=REPLAY canonical=SUCCESS duration_ms=26 error_category=null
timestamp=2026-12-16T11:22:48.826Z level=INFO thread=pool-1-thread-12 logger=d.bankdemo.transactions tx_id=K6-1797420168409-65 correlation=30fef471-f7e9-4e27-b701-ddebfe7bd426 source=***-B destination=- operation=WITHDRAWAL outcome=REPLAY canonical=SUCCESS duration_ms=21 error_category=null
```

**Business & validation rejections (`REJECTED`):**
```text
timestamp=2026-12-16T11:22:48.744Z level=WARN thread=pool-1-thread-5 logger=d.bankdemo.transactions tx_id=K6-1797420168409-24 correlation=7328c10e-40fa-4d5f-961e-909648108e39 source=- destination=***VE operation=DEPOSIT outcome=REJECTED canonical=REJECTED duration_ms=157 error_category=INACTIVE_ACCOUNT
timestamp=2026-12-16T11:22:48.776Z level=WARN thread=pool-1-thread-9 logger=d.bankdemo.transactions tx_id=K6-1797420168409-49 correlation=fe55358b-7bf4-48a6-8534-de2361815598 source=***-A destination=- operation=WITHDRAWAL outcome=REJECTED canonical=REJECTED duration_ms=81 error_category=INSUFFICIENT_BALANCE
timestamp=2026-12-16T11:22:48.831Z level=WARN thread=pool-1-thread-1 logger=d.bankdemo.transactions tx_id=K6-1797420168409-74 correlation=174dcac1-6f2c-48ab-b013-43d7920e27ba source=- destination=***VE operation=DEPOSIT outcome=REJECTED canonical=REJECTED duration_ms=47 error_category=INACTIVE_ACCOUNT
```

**Final transactions at completion:**
```text
timestamp=2026-12-16T11:26:34.766Z level=INFO thread=pool-1-thread-6 logger=d.bankdemo.transactions tx_id=K6-1797420168409-49992 correlation=955fb19b-0e29-44c8-b20f-9543918bef8c source=- destination=***-A operation=DEPOSIT outcome=SUCCESS canonical=SUCCESS duration_ms=362 error_category=null
timestamp=2026-12-16T11:26:34.772Z level=INFO thread=pool-1-thread-8 logger=d.bankdemo.transactions tx_id=K6-1797420168409-49928 correlation=d2e165fb-3b61-45a3-946e-e64eb1469ec8 source=***-A destination=***-B operation=TRANSFER outcome=SUCCESS canonical=SUCCESS duration_ms=700 error_category=null
timestamp=2026-12-16T11:26:34.777Z level=INFO thread=pool-1-thread-11 logger=d.bankdemo.transactions tx_id=K6-1797420168409-49990 correlation=febcd6e3-1140-40a1-a253-27aa7ddba834 source=- destination=***-A operation=DEPOSIT outcome=SUCCESS canonical=SUCCESS duration_ms=407 error_category=null
timestamp=2026-12-16T11:26:34.783Z level=INFO thread=pool-1-thread-10 logger=d.bankdemo.transactions tx_id=K6-1797420168409-49954 correlation=7eae61cd-ffd3-4e35-ae95-6255f892c28e source=***-A destination=- operation=WITHDRAWAL outcome=SUCCESS canonical=SUCCESS duration_ms=559 error_category=null
```

---

## 8. How to Re-Run

1. Start the Banking API server:
   ```powershell
   $env:BANK_DB_PASSWORD = '<your-postgres-password>'
   mvn compile exec:java "-Dexec.args=server 8080" 2> load-test/server.log
   ```
2. Run the 50,000-transaction Grafana k6 suite in a second terminal:
   ```powershell
   k6 run --summary-export=load-test/k6-summary.json load-test/k6-50k-transactions.js
   ```
