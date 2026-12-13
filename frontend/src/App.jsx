import React, { useCallback, useEffect, useState } from "react";
import { api } from "./api.js";

const OPERATIONS = ["DEPOSIT", "WITHDRAWAL", "TRANSFER"];
const CHANNELS = ["ATM", "MOBILE", "WEB", "BRANCH"];

function newTxId(prefix = "UI") {
  return `${prefix}-${Date.now().toString(36).toUpperCase()}-${Math.floor(Math.random() * 900 + 100)}`;
}

function formatInr(amount) {
  const num = Number(amount);
  if (Number.isNaN(num)) return amount ?? "-";
  return new Intl.NumberFormat("en-IN", {
    style: "currency",
    currency: "INR",
    minimumFractionDigits: 2,
    maximumFractionDigits: 2,
  }).format(num);
}

function OutcomeBadge({ value }) {
  const normalized = (value || "PENDING").toUpperCase();
  const tone =
    normalized === "SUCCESS"
      ? "badge-success"
      : normalized === "REPLAY"
      ? "badge-replay"
      : normalized === "REJECTED" || normalized === "CONFLICT"
      ? "badge-warn"
      : normalized === "FAILED" || normalized === "UNRESOLVED"
      ? "badge-error"
      : "badge-neutral";
  return <span className={`badge ${tone}`}>{normalized}</span>;
}

export default function App() {
  const [tab, setTab] = useState("console");
  const [health, setHealth] = useState(null);
  const [accounts, setAccounts] = useState([]);
  const [transactions, setTransactions] = useState([]);
  const [audits, setAudits] = useState([]);
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(false);

  const [form, setForm] = useState({
    id: newTxId("TX"),
    operation: "DEPOSIT",
    source: "ACC-A",
    destination: "ACC-B",
    amount: "100.00",
    channel: "WEB",
  });
  const [lastResult, setLastResult] = useState(null);
  const [raceResult, setRaceResult] = useState(null);

  const [reportFilter, setReportFilter] = useState({
    customer: "C-DEMO-1",
    from: "2026-01-01",
    until: "2030-01-01",
    threshold: 0,
  });
  const [reportsData, setReportsData] = useState(null);
  const [plansData, setPlansData] = useState(null);

  const refreshAll = useCallback(async () => {
    setError("");
    try {
      const h = await api.health();
      setHealth(h);
      if (h.initialized) {
        const [accts, txs, aud] = await Promise.all([
          api.accounts(),
          api.transactions(40),
          api.audits(40),
        ]);
        setAccounts(accts);
        setTransactions(txs);
        setAudits(aud);
      } else {
        setAccounts([]);
        setTransactions([]);
        setAudits([]);
      }
    } catch (err) {
      setHealth(null);
      setError(`Backend unreachable: ${err.message}`);
    }
  }, []);

  useEffect(() => {
    refreshAll();
  }, [refreshAll]);

  async function handleInitDb() {
    setLoading(true);
    setError("");
    try {
      await api.initDb();
      await refreshAll();
    } catch (err) {
      setError(err.message);
    } finally {
      setLoading(false);
    }
  }

  function buildPayload(overrides = {}) {
    const merged = { ...form, ...overrides };
    return {
      id: merged.id,
      operation: merged.operation,
      source: merged.operation === "DEPOSIT" ? null : merged.source,
      destination: merged.operation === "WITHDRAWAL" ? null : merged.destination,
      amount: merged.amount,
      channel: merged.channel,
    };
  }

  async function handleSubmitTransaction(e) {
    e.preventDefault();
    setLoading(true);
    setError("");
    try {
      const result = await api.submitTransaction(buildPayload());
      setLastResult(result);
      await refreshAll();
    } catch (err) {
      setError(err.message);
    } finally {
      setLoading(false);
    }
  }

  async function handleReplay() {
    setLoading(true);
    setError("");
    try {
      const result = await api.submitTransaction(buildPayload());
      setLastResult(result);
      await refreshAll();
    } catch (err) {
      setError(err.message);
    } finally {
      setLoading(false);
    }
  }

  async function handleConflict() {
    setLoading(true);
    setError("");
    const bumped = String(Number(form.amount || "10") + 1);
    try {
      const result = await api.submitTransaction(buildPayload({ amount: bumped }));
      setLastResult(result);
      await refreshAll();
    } catch (err) {
      setError(err.message);
    } finally {
      setLoading(false);
    }
  }

  async function runScenario(label, workers, requests) {
    setLoading(true);
    setError("");
    try {
      const res = await api.submitBatch({ workers, requests });
      setRaceResult({ label, ...res });
      await refreshAll();
    } catch (err) {
      setError(err.message);
    } finally {
      setLoading(false);
    }
  }

  async function loadReports(withPlans = false) {
    setLoading(true);
    setError("");
    try {
      const data = await api.reports(reportFilter);
      setReportsData(data);
      if (withPlans) {
        const p = await api.plans(reportFilter);
        setPlansData(p);
      }
    } catch (err) {
      setError(err.message);
    } finally {
      setLoading(false);
    }
  }

  return (
    <div className="shell">
      <header className="topbar">
        <div>
          <p className="eyebrow">Java 17 • PostgreSQL • Concurrency &amp; Idempotency</p>
          <h1>Banking Transaction Processing Engine</h1>
        </div>
        <div className="topbar-actions">
          <div className={`status-pill ${health ? "online" : "offline"}`}>
            <span className="dot" />
            {health
              ? `Connected (${health.schema}${health.initialized ? "" : " · uninitialized"})`
              : "API Disconnected"}
          </div>
          <button className="btn btn-secondary" onClick={refreshAll} disabled={loading}>
            Refresh
          </button>
          <button className="btn btn-primary" onClick={handleInitDb} disabled={loading}>
            Init / Seed DB
          </button>
        </div>
      </header>

      {error && <div className="alert-error">{error}</div>}

      <section className="accounts-grid">
        {accounts.length === 0 ? (
          <div className="card empty-card">
            No accounts loaded. Start the backend server (`server 8080`) and click{" "}
            <strong>Init / Seed DB</strong>.
          </div>
        ) : (
          accounts.map((acc) => (
            <div key={acc.accountId} className="card account-card">
              <div className="account-header">
                <span className="mono account-id">{acc.accountId}</span>
                <span className={`badge ${acc.active ? "badge-success" : "badge-warn"}`}>
                  {acc.active ? "ACTIVE" : "INACTIVE"}
                </span>
              </div>
              <div className="balance">{formatInr(acc.balance)}</div>
              <div className="customer-meta">
                {acc.customerName} <span className="mono">({acc.customerId})</span>
              </div>
            </div>
          ))
        )}
      </section>

      <nav className="tabs">
        {[
          ["console", "Transaction Console"],
          ["concurrency", "Concurrency & Idempotency Lab"],
          ["ledger", "Ledger & Audit Trail"],
          ["reports", "SQL Reports & Query Plans"],
        ].map(([key, label]) => (
          <button
            key={key}
            className={`tab ${tab === key ? "active" : ""}`}
            onClick={() => {
              setTab(key);
              if (key === "reports" && !reportsData) loadReports(true);
            }}
          >
            {label}
          </button>
        ))}
      </nav>

      {tab === "console" && (
        <section className="panel-grid">
          <form className="card form-card" onSubmit={handleSubmitTransaction}>
            <h2>Submit Transaction</h2>
            <div className="field-row">
              <label>
                Transaction ID
                <div className="inline-input">
                  <input
                    className="mono"
                    value={form.id}
                    onChange={(e) => setForm({ ...form, id: e.target.value })}
                    required
                  />
                  <button
                    type="button"
                    className="btn btn-ghost"
                    onClick={() => setForm({ ...form, id: newTxId("TX") })}
                  >
                    New ID
                  </button>
                </div>
              </label>
              <label>
                Operation
                <select
                  value={form.operation}
                  onChange={(e) => setForm({ ...form, operation: e.target.value })}
                >
                  {OPERATIONS.map((op) => (
                    <option key={op} value={op}>
                      {op}
                    </option>
                  ))}
                </select>
              </label>
            </div>

            <div className="field-row">
              {form.operation !== "DEPOSIT" && (
                <label>
                  Source Account
                  <input
                    className="mono"
                    value={form.source}
                    onChange={(e) => setForm({ ...form, source: e.target.value })}
                    placeholder="ACC-A"
                  />
                </label>
              )}
              {form.operation !== "WITHDRAWAL" && (
                <label>
                  Destination Account
                  <input
                    className="mono"
                    value={form.destination}
                    onChange={(e) => setForm({ ...form, destination: e.target.value })}
                    placeholder="ACC-B"
                  />
                </label>
              )}
            </div>

            <div className="field-row">
              <label>
                Amount (INR)
                <input
                  className="mono"
                  value={form.amount}
                  onChange={(e) => setForm({ ...form, amount: e.target.value })}
                  placeholder="100.00"
                  required
                />
              </label>
              <label>
                Channel
                <select
                  value={form.channel}
                  onChange={(e) => setForm({ ...form, channel: e.target.value })}
                >
                  {CHANNELS.map((ch) => (
                    <option key={ch} value={ch}>
                      {ch}
                    </option>
                  ))}
                </select>
              </label>
            </div>

            <div className="button-bar">
              <button type="submit" className="btn btn-primary" disabled={loading}>
                Execute Transaction
              </button>
              <button
                type="button"
                className="btn btn-secondary"
                onClick={handleReplay}
                disabled={loading}
              >
                Replay Same ID
              </button>
              <button
                type="button"
                className="btn btn-secondary"
                onClick={handleConflict}
                disabled={loading}
              >
                Test ID Conflict (+₹1)
              </button>
            </div>
          </form>

          <div className="card result-card">
            <h2>Execution Outcome</h2>
            {!lastResult ? (
              <p className="muted">
                Submit a transaction to inspect canonical outcome, idempotent replay, conflict
                detection, and correlation ID.
              </p>
            ) : (
              <dl className="kv-list">
                <dt>Transaction ID</dt>
                <dd className="mono">{lastResult.id || "-"}</dd>
                <dt>Outcome</dt>
                <dd>
                  <OutcomeBadge value={lastResult.outcome} />
                </dd>
                <dt>Canonical DB Status</dt>
                <dd className="mono">{lastResult.canonicalStatus || "null"}</dd>
                <dt>Reason</dt>
                <dd className="mono">{lastResult.reason || "none"}</dd>
                <dt>Correlation ID</dt>
                <dd className="mono">{lastResult.correlationId}</dd>
              </dl>
            )}
          </div>
        </section>
      )}

      {tab === "concurrency" && (
        <section className="concurrency-section">
          <div className="scenario-grid">
            <div className="card scenario-card">
              <h3>Mandatory Withdrawal Race</h3>
              <p className="muted">
                Fires two concurrent withdrawals on <code>ACC-A</code> behind a start barrier:
                <strong> ₹7,000</strong> and <strong>₹5,000</strong>. Only one may succeed when
                balance is below ₹12,000.
              </p>
              <button
                className="btn btn-primary"
                disabled={loading}
                onClick={() => {
                  const tag = newTxId("RACE");
                  runScenario("Competing Withdrawals (₹7,000 vs ₹5,000 on ACC-A)", 2, [
                    { id: `${tag}-7K`, operation: "WITHDRAWAL", source: "ACC-A", amount: "7000", channel: "ATM" },
                    { id: `${tag}-5K`, operation: "WITHDRAWAL", source: "ACC-A", amount: "5000", channel: "ATM" },
                  ]);
                }}
              >
                Run 2-Thread Withdrawal Race
              </button>
            </div>

            <div className="card scenario-card">
              <h3>8x Duplicate Deposit Storm</h3>
              <p className="muted">
                Submits 8 identical <strong>₹250.00</strong> deposits to <code>ACC-B</code>{" "}
                simultaneously under one transaction ID. Expect <code>1 SUCCESS</code> +{" "}
                <code>7 REPLAY</code>.
              </p>
              <button
                className="btn btn-primary"
                disabled={loading}
                onClick={() => {
                  const id = newTxId("STORM");
                  const requests = Array.from({ length: 8 }, () => ({
                    id,
                    operation: "DEPOSIT",
                    destination: "ACC-B",
                    amount: "250.00",
                    channel: "MOBILE",
                  }));
                  runScenario("8x Simultaneous Duplicate Deposits", 8, requests);
                }}
              >
                Run 8-Thread Duplicate Storm
              </button>
            </div>

            <div className="card scenario-card">
              <h3>Opposite-Direction Transfers</h3>
              <p className="muted">
                Runs <code>ACC-A → ACC-B</code> (₹200) and <code>ACC-B → ACC-A</code> (₹300)
                simultaneously. Deterministic ascending lock order prevents deadlocks.
              </p>
              <button
                className="btn btn-primary"
                disabled={loading}
                onClick={() => {
                  const tag = newTxId("XFER");
                  runScenario("Opposite-Direction Concurrent Transfers", 2, [
                    { id: `${tag}-AB`, operation: "TRANSFER", source: "ACC-A", destination: "ACC-B", amount: "200", channel: "WEB" },
                    { id: `${tag}-BA`, operation: "TRANSFER", source: "ACC-B", destination: "ACC-A", amount: "300", channel: "BRANCH" },
                  ]);
                }}
              >
                Run Opposite Transfers
              </button>
            </div>
          </div>

          {raceResult && (
            <div className="card">
              <div className="section-head">
                <h3>{raceResult.label}</h3>
                <span className="muted mono">
                  workers={raceResult.workers} · count={raceResult.count} · {raceResult.elapsedMs} ms
                </span>
              </div>
              <div className="table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>Transaction ID</th>
                      <th>Outcome</th>
                      <th>Canonical Status</th>
                      <th>Reason</th>
                      <th>Correlation ID</th>
                    </tr>
                  </thead>
                  <tbody>
                    {raceResult.results.map((r, idx) => (
                      <tr key={`${r.id}-${idx}`}>
                        <td className="mono">{r.id}</td>
                        <td><OutcomeBadge value={r.outcome} /></td>
                        <td className="mono">{r.canonicalStatus || "-"}</td>
                        <td className="mono">{r.reason || "-"}</td>
                        <td className="mono">{r.correlationId}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          )}
        </section>
      )}

      {tab === "ledger" && (
        <section className="ledger-stack">
          <div className="card">
            <div className="section-head">
              <h2>Canonical Transactions ({transactions.length})</h2>
              <span className="muted">Persisted rows in bank_transaction + failed_transaction</span>
            </div>
            <div className="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>ID</th>
                    <th>Operation</th>
                    <th>Source</th>
                    <th>Destination</th>
                    <th>Amount</th>
                    <th>Channel</th>
                    <th>Status</th>
                    <th>Reason</th>
                  </tr>
                </thead>
                <tbody>
                  {transactions.map((tx) => (
                    <tr key={tx.transactionId}>
                      <td className="mono">{tx.transactionId}</td>
                      <td>{tx.operation}</td>
                      <td className="mono">{tx.source || "-"}</td>
                      <td className="mono">{tx.destination || "-"}</td>
                      <td className="mono">{tx.amount}</td>
                      <td>{tx.channel}</td>
                      <td><OutcomeBadge value={tx.status} /></td>
                      <td className="mono">{tx.reason || "-"}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>

          <div className="card">
            <div className="section-head">
              <h2>Audit Trail ({audits.length})</h2>
              <span className="muted">Every attempt recorded in transaction_audit</span>
            </div>
            <div className="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>Audit ID</th>
                    <th>Tx ID</th>
                    <th>Operation</th>
                    <th>Outcome</th>
                    <th>Reason</th>
                    <th>Worker</th>
                    <th>Elapsed</th>
                    <th>Correlation ID</th>
                  </tr>
                </thead>
                <tbody>
                  {audits.map((a) => (
                    <tr key={a.auditId}>
                      <td className="mono">{a.auditId}</td>
                      <td className="mono">{a.transactionId || "-"}</td>
                      <td>{a.operation}</td>
                      <td><OutcomeBadge value={a.outcome} /></td>
                      <td className="mono">{a.reason || "-"}</td>
                      <td className="mono">{a.worker}</td>
                      <td className="mono">{a.elapsedMs} ms</td>
                      <td className="mono">{a.correlationId}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        </section>
      )}

      {tab === "reports" && (
        <section className="ledger-stack">
          <div className="card filter-bar">
            <label>
              Customer
              <input
                className="mono"
                value={reportFilter.customer}
                onChange={(e) => setReportFilter({ ...reportFilter, customer: e.target.value })}
              />
            </label>
            <label>
              From (UTC)
              <input
                type="date"
                value={reportFilter.from}
                onChange={(e) => setReportFilter({ ...reportFilter, from: e.target.value })}
              />
            </label>
            <label>
              Until (UTC, exclusive)
              <input
                type="date"
                value={reportFilter.until}
                onChange={(e) => setReportFilter({ ...reportFilter, until: e.target.value })}
              />
            </label>
            <label>
              Threshold
              <input
                type="number"
                min="0"
                value={reportFilter.threshold}
                onChange={(e) =>
                  setReportFilter({ ...reportFilter, threshold: Number(e.target.value || 0) })
                }
              />
            </label>
            <div className="filter-actions">
              <button className="btn btn-primary" onClick={() => loadReports(true)} disabled={loading}>
                Run Reports &amp; EXPLAIN Plans
              </button>
            </div>
          </div>

          {reportsData &&
            Object.entries(reportsData.reports).map(([name, table]) => (
              <div key={name} className="card">
                <div className="section-head">
                  <h3 className="mono">{name}</h3>
                  <span className="muted">{table.rows.length} row(s)</span>
                </div>
                <div className="table-wrap">
                  <table>
                    <thead>
                      <tr>
                        {table.columns.map((col) => (
                          <th key={col}>{col}</th>
                        ))}
                      </tr>
                    </thead>
                    <tbody>
                      {table.rows.length === 0 ? (
                        <tr>
                          <td colSpan={table.columns.length} className="muted">
                            No matching rows.
                          </td>
                        </tr>
                      ) : (
                        table.rows.map((row, idx) => (
                          <tr key={idx}>
                            {row.map((cell, cIdx) => (
                              <td key={cIdx} className="mono">
                                {cell ?? "-"}
                              </td>
                            ))}
                          </tr>
                        ))
                      )}
                    </tbody>
                  </table>
                </div>
              </div>
            ))}

          {plansData && (
            <div className="card">
              <h3>EXPLAIN (ANALYZE, BUFFERS) Query Plans</h3>
              {Object.entries(plansData.reports).map(([name, table]) => (
                <div key={name} className="plan-block">
                  <h4 className="mono">{name}</h4>
                  <pre className="plan-pre">{table.rows.map((r) => r[0]).join("\n")}</pre>
                </div>
              ))}
            </div>
          )}
        </section>
      )}
    </div>
  );
}
