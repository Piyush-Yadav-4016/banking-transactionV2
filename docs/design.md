# Transaction design

## Architecture

```mermaid
flowchart TD
    Input["CLI or workload generator"] --> Pool["Bounded worker pool for batches"]
    Input --> Service["Transaction service"]
    Pool --> Service
    Service --> JDBC["JDBC store and connection pool"]
    JDBC --> PG["PostgreSQL"]
    Service --> Logs["Structured logs"]
    PG --> Reports["Reports and benchmark checks"]
```

```mermaid
erDiagram
    CUSTOMER ||--o{ ACCOUNT : owns
    ACCOUNT o|--o{ BANK_TRANSACTION : source
    ACCOUNT o|--o{ BANK_TRANSACTION : destination
    BANK_TRANSACTION o|--o{ TRANSACTION_AUDIT : has
    BANK_TRANSACTION ||--o| FAILED_TRANSACTION : has
```

## Transaction boundary and recovery

1. Normalize the request. The stable identity includes operation, source, destination, canonical decimal amount and channel. PostgreSQL enforces one row per client transaction ID. Intake uses an autocommit insert with `ON CONFLICT DO NOTHING` and saves a new request as `PENDING`.
2. Start a JDBC transaction at Read Committed and lock the canonical request row with `FOR UPDATE`. Reuse its outcome on an exact replay. Record a conflict attempt if the payload differs. A pending request can be resumed by the same ID after a process or connection failure.
3. Validate the operation and resolve accounts. The service obtains `FOR NO KEY UPDATE` row locks in ascending account-ID order for every transfer. This serializes balance writers while permitting the key-share locks that foreign-key checks can take. Assess active status and available balance under the lock. Amounts use `BigDecimal` and PostgreSQL `NUMERIC(19,2)`.
4. Create a savepoint, apply the debit and credit through a single JDBC connection, then write the canonical status and audit. Commit before returning a terminal outcome. A SQL failure during the balance writes rolls back to the savepoint before storing a terminal technical failure and audit.
5. If the connection breaks or commit cannot be confirmed, roll back where possible and return `UNRESOLVED` with a correlation ID. The next exact retry uses the canonical database state. Invalid request IDs cannot participate in idempotency and receive an attempt audit keyed by a generated correlation ID.

Under the withdrawal race, a successful ₹7,000 withdrawal leaves ₹3,000 so the ₹5,000 attempt is rejected, or the reverse order leaves ₹5,000 after the ₹5,000 succeeds. Acquiring account locks in the same order also prevents the simple A→B / B→A deadlock pattern. This assignment assumes account references remain fixed. The schema’s check constraint protects against negative account balances even if validation is bypassed by a future internal write path.

## Outcomes and logs

| Outcome | Canonical record | Financial effect |
| --- | --- | --- |
| `SUCCESS` | Terminal success and one success audit | Applied once |
| `REJECTED` | Terminal validation or business rejection when the request ID is valid | Zero |
| `FAILED` | Terminal balance-write failure after savepoint rollback | Zero |
| `REPLAY` | Original terminal result returned with its reason | Zero additional effect |
| `CONFLICT` | Separate attempt audit for different payload under the same ID | Zero additional effect |
| `UNRESOLVED` | Database state must be resolved by a same-ID retry | Depends on canonical state |

Logback writes timestamped key-value events through SLF4J. Results and audit share a correlation ID. The log uses masked synthetic account references. Database writes run through prepared statements. Database status and audit are authoritative after commit.

## SQL report definitions and indexes

- **Top 10 account volume and threshold report.** Count only committed successful operations. Each account involved in a transfer receives one count. The threshold report uses strictly more than N.
- **Daily totals.** Use UTC day of completion and a half-open timestamp range. Each successful transfer contributes its amount once.
- **Failures by reason.** Group by terminal status and stable reason. Technical failures and business rejections appear on separate rows.
- **Customer history.** Use both resolved source and destination accounts across statuses, with a union that removes duplicate transaction IDs for internal transfers. Requests whose account references cannot resolve to the customer cannot be attributed to that customer. Pending intake has no resolved account columns yet.

The unique transaction ID index backs intake and canonical request lookups. The account customer index and source and destination history indexes support each side of the history query. The partial successful-completion index supports bounded daily reports. The audit foreign-key index supports investigation by transaction ID. Validate planner choices against the captured plans. Broad reports may favor a sequential scan.

## Batch execution

The CLI benchmark uses one fixed-size thread pool per run and caps submitted-but-uncollected tasks at 256. Connection pool capacity stays the same across all four worker counts. Each worker borrows a connection per database phase, and all monetary writes for a request share one execution connection.

[PostgreSQL 17 row locks](https://www.postgresql.org/docs/17/explicit-locking.html) · [PostgreSQL 17 transaction isolation](https://www.postgresql.org/docs/17/transaction-iso.html) · [Reading EXPLAIN plans](https://www.postgresql.org/docs/17/using-explain.html)
