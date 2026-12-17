import React, { useCallback, useEffect, useState } from "react";
import { api } from "./api.js";

const OPERATIONS = [
  { id: "DEPOSIT", label: "Deposit", hint: "Add money to an account" },
  { id: "WITHDRAWAL", label: "Withdraw", hint: "Take money from an account" },
  { id: "TRANSFER", label: "Transfer", hint: "Move money between two accounts" },
];
const CHANNELS = ["WEB", "MOBILE", "ATM", "BRANCH"];

const REPORT_LABELS = {
  top_accounts: "Top 10 Accounts by Volume",
  failure_reasons: "Failures & Rejections by Reason",
  daily_totals: "Daily Totals by Operation (UTC)",
  above_threshold: "Accounts Above Transaction Threshold",
  customer_history: "Customer Transaction History",
};

function newTxId(prefix = "TX") {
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

function describeOutcome(result) {
  if (!result) return null;
  switch (result.outcome) {
    case "SUCCESS":
      return { tone: "success", title: "Transaction Completed", detail: "Committed to database and audit log." };
    case "REPLAY":
      return {
        tone: "replay",
        title: "Idempotent Replay (No Extra Charge)",
        detail: `Returned previous canonical status (${result.canonicalStatus}) without changing balances.`,
      };
    case "CONFLICT":
      return {
        tone: "warn",
        title: "Duplicate ID Conflict",
        detail: "This Transaction ID already exists with different details. No money was moved.",
      };
    case "REJECTED":
      return {
        tone: "warn",
        title: "Transaction Rejected",
        detail: `Blocked by business rule: ${result.reason || "Validation failed"}.`,
      };
    default:
      return {
        tone: "error",
        title: `Outcome: ${result.outcome}`,
        detail: result.reason || "Check server logs for details.",
      };
  }
}

export default function App() {
  const [tab, setTab] = useState("send");
  const [activityView, setActivityView] = useState("transactions");
  const [showPlans, setShowPlans] = useState(false);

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
  const [lastPayload, setLastPayload] = useState(null);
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
          api.transactions(30),
          api.audits(30),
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
      setError(`Backend not reachable on port 8080 (${err.message}).`);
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

  async function handleResetDemo() {
    setLoading(true);
    setError("");
    try {
      await api.resetDemo();
      setLastResult(null);
      setLastPayload(null);
      setRaceResult(null);
      setForm((prev) => ({ ...prev, id: newTxId("TX") }));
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

  async function submitWithPayload(payload, generateNextId = false) {
    setLoading(true);
    setError("");
    try {
      const result = await api.submitTransaction(payload);
      setLastResult(result);
      setLastPayload(payload);
      if (generateNextId) {
        setForm((prev) => ({ ...prev, id: newTxId("TX") }));
      }
      await refreshAll();
    } catch (err) {
      setError(err.message);
    } finally {
      setLoading(false);
    }
  }

  async function handleSubmitTransaction(e) {
    e.preventDefault();
    await submitWithPayload(buildPayload(), true);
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

  async function loadReports() {
    setLoading(true);
    setError("");
    try {
      const [rep, pl] = await Promise.all([api.reports(reportFilter), api.plans(reportFilter)]);
      setReportsData(rep);
      setPlansData(pl);
    } catch (err) {
      setError(err.message);
    } finally {
      setLoading(false);
    }
  }

  const outcomeSummary = describeOutcome(lastResult);
  const currentOp = OPERATIONS.find((o) => o.id === form.operation);

  return (
    <div className="shell">
      <header className="topbar">
        <div>
          <h1>Bank Transaction Demo</h1>
          <p className="subtitle">Simple view of balances, concurrency safety, and audit logs</p>
        </div>
        <div className="topbar-actions">
          <span className={`status-pill ${health ? "online" : "offline"}`}>
            <span className="dot" />
            {health ? "Server Online" : "Server Offline"}
          </span>
          <button className="btn btn-secondary" onClick={refreshAll} disabled={loading}>
            Refresh
          </button>
          <button className="btn btn-secondary" onClick={handleResetDemo} disabled={loading}>
            Reset Demo Data
          </button>
          <button className="btn btn-primary" onClick={handleInitDb} disabled={loading}>
            Setup / Seed DB
          </button>
        </div>
      </header>

      {error && <div className="alert-error">{error}</div>}

      <section className="accounts-grid">
        {accounts.length === 0 ? (
          <div className="card empty-card">
            No accounts found yet. Click <strong>Setup / Seed DB</strong> above to create the demo
            accounts.
          </div>
        ) : (
          accounts.map((acc) => (
            <div key={acc.accountId} className={`card account-card ${acc.active ? "" : "inactive-card"}`}>
              <div className="account-header">
                <span className="account-id">{acc.accountId}</span>
                <span className={`badge ${acc.active ? "badge-success" : "badge-warn"}`}>
                  {acc.active ? "Active" : "Inactive"}
                </span>
              </div>
              <div className="balance">{formatInr(acc.balance)}</div>
              <div className="customer-meta">
                {acc.customerName} ({acc.customerId})
              </div>
            </div>
          ))
        )}
      </section>

      <nav className="tabs">
        {[
          ["send", "1. Send Money"],
          ["concurrency", "2. Concurrency Tests"],
          ["activity", "3. Activity & Reports"],
        ].map(([key, label]) => (
          <button
            key={key}
            className={`tab ${tab === key ? "active" : ""}`}
            onClick={() => {
              setTab(key);
              if (key === "activity" && !reportsData) loadReports();
            }}
          >
            {label}
          </button>
        ))}
      </nav>

      {tab === "send" && (
        <section className="panel-grid">
          <form className="card form-card" onSubmit={handleSubmitTransaction}>
            <div className="segmented">
              {OPERATIONS.map((op) => (
                <button
                  key={op.id}
                  type="button"
                  className={`seg-btn ${form.operation === op.id ? "active" : ""}`}
                  onClick={() => setForm({ ...form, operation: op.id })}
                >
                  {op.label}
                </button>
              ))}
            </div>
            <p className="helper-text">{currentOp?.hint}</p>

            <div className="field-row">
              {form.operation !== "DEPOSIT" && (
                <label>
                  From Account
                  <select
                    value={form.source}
                    onChange={(e) => setForm({ ...form, source: e.target.value })}
                  >
                    {accounts.map((a) => (
                      <option key={a.accountId} value={a.accountId}>
                        {a.accountId} ({formatInr(a.balance)})
                      </option>
                    ))}
                    <option value="MISSING">MISSING (Test unknown account)</option>
                  </select>
                </label>
              )}

              {form.operation !== "WITHDRAWAL" && (
                <label>
                  To Account
                  <select
                    value={form.destination}
                    onChange={(e) => setForm({ ...form, destination: e.target.value })}
                  >
                    {accounts.map((a) => (
                      <option key={a.accountId} value={a.accountId}>
                        {a.accountId} ({formatInr(a.balance)})
                      </option>
                    ))}
                    <option value="MISSING">MISSING (Test unknown account)</option>
                  </select>
                </label>
              )}
            </div>

            <div className="field-row">
              <label>
                Amount (INR)
                <input
                  className="mono"
                  inputMode="decimal"
                  value={form.amount}
                  onChange={(e) => {
                    const next = e.target.value;
                    if (/^\d*(\.\d{0,2})?$/.test(next)) {
                      setForm({ ...form, amount: next });
                    }
                  }}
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

            <label>
              Transaction ID (for idempotency)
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

            <div className="button-bar">
              <button type="submit" className="btn btn-primary" disabled={loading}>
                {loading ? "Processing..." : `Submit ${currentOp?.label}`}
              </button>
            </div>
          </form>

          <div className="card result-card">
            <h2>Result</h2>
            {!lastResult ? (
              <div className="empty-state">
                Submit a transaction on the left to see the live outcome and test idempotent retries.
              </div>
            ) : (
              <>
                <div className={`outcome-banner tone-${outcomeSummary.tone}`}>
                  <div className="outcome-top">
                    <strong>{outcomeSummary.title}</strong>
                    <OutcomeBadge value={lastResult.outcome} />
                  </div>
                  <p>{outcomeSummary.detail}</p>
                </div>

                <div className="quick-test-box">
                  <span className="helper-text">Test idempotency with this same Transaction ID:</span>
                  <div className="button-bar">
                    <button
                      type="button"
                      className="btn btn-secondary"
                      onClick={() => submitWithPayload(lastPayload || buildPayload(), false)}
                      disabled={loading || !lastPayload}
                    >
                      Retry Same Request (Replay)
                    </button>
                    <button
                      type="button"
                      className="btn btn-secondary"
                      onClick={() => {
                        const base = lastPayload || buildPayload();
                        submitWithPayload(
                          { ...base, amount: String(Number(base.amount || "10") + 1) },
                          false
                        );
                      }}
                      disabled={loading || !lastPayload}
                    >
                      Send Different Amount (Conflict)
                    </button>
                  </div>
                </div>

                <div className="meta-footer mono">
                  <span>ID: {lastResult.id}</span>
                  <span>Category: {lastResult.errorCategory || "NONE"}</span>
                  <span>Status: {lastResult.canonicalStatus || "null"}</span>
                  <span>Correlation: {lastResult.correlationId}</span>
                </div>
              </>
            )}
          </div>
        </section>
      )}

      {tab === "concurrency" && (
        <section className="concurrency-section">
          <div className="scenario-grid">
            <div className="card scenario-card">
              <span className="pill-tag">2 Threads</span>
              <h3>Withdrawal Race</h3>
              <p className="muted">
                Withdraws <strong>₹7,000</strong> and <strong>₹5,000</strong> from{" "}
                <code>ACC-A</code> at the exact same moment. Only one can succeed if balance is
                under ₹12,000.
              </p>
              <button
                className="btn btn-primary"
                disabled={loading}
                onClick={() => {
                  const tag = newTxId("RACE");
                  runScenario("2-Thread Withdrawal Race (ACC-A)", 2, [
                    { id: `${tag}-7K`, operation: "WITHDRAWAL", source: "ACC-A", amount: "7000", channel: "ATM" },
                    { id: `${tag}-5K`, operation: "WITHDRAWAL", source: "ACC-A", amount: "5000", channel: "ATM" },
                  ]);
                }}
              >
                Run Withdrawal Race
              </button>
            </div>

            <div className="card scenario-card">
              <span className="pill-tag">8 Threads</span>
              <h3>Duplicate Deposit Storm</h3>
              <p className="muted">
                Sends <strong>8 identical ₹250</strong> deposits to <code>ACC-B</code> using one
                Transaction ID. Money is added once; the other 7 are safe <code>REPLAY</code>s.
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
                  runScenario("8-Thread Duplicate Deposit Storm (ACC-B)", 8, requests);
                }}
              >
                Run Duplicate Storm
              </button>
            </div>

            <div className="card scenario-card">
              <span className="pill-tag">Deadlock Safe</span>
              <h3>Opposite Transfers</h3>
              <p className="muted">
                Runs <code>ACC-A → ACC-B</code> (₹200) and <code>ACC-B → ACC-A</code> (₹300)
                together. Ordered row locking prevents deadlocks.
              </p>
              <button
                className="btn btn-primary"
                disabled={loading}
                onClick={() => {
                  const tag = newTxId("XFER");
                  runScenario("Opposite-Direction Transfers", 2, [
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
                <div>
                  <h3>{raceResult.label}</h3>
                  <span className="muted">
                    {raceResult.workers} parallel workers · {raceResult.count} requests ·{" "}
                    <strong>{raceResult.elapsedMs} ms</strong>
                  </span>
                </div>
                <div className="summary-pills">
                  {["SUCCESS", "REPLAY", "REJECTED"].map((status) => {
                    const count = raceResult.results.filter((r) => r.outcome === status).length;
                    if (!count) return null;
                    return (
                      <span key={status} className="summary-chip">
                        {count} {status}
                      </span>
                    );
                  })}
                </div>
              </div>
              <div className="table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>Transaction ID</th>
                      <th>Outcome</th>
                      <th>Reason</th>
                    </tr>
                  </thead>
                  <tbody>
                    {raceResult.results.map((r, idx) => (
                      <tr key={`${r.id}-${idx}`}>
                        <td className="mono">{r.id}</td>
                        <td><OutcomeBadge value={r.outcome} /></td>
                        <td className="mono">{r.reason || "-"}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          )}
        </section>
      )}

      {tab === "activity" && (
        <section className="ledger-stack">
          <div className="card">
            <div className="section-head">
              <div className="segmented small">
                <button
                  type="button"
                  className={`seg-btn ${activityView === "transactions" ? "active" : ""}`}
                  onClick={() => setActivityView("transactions")}
                >
                  Recent Transactions ({transactions.length})
                </button>
                <button
                  type="button"
                  className={`seg-btn ${activityView === "audits" ? "active" : ""}`}
                  onClick={() => setActivityView("audits")}
                >
                  Audit Log ({audits.length})
                </button>
              </div>
              <button className="btn btn-ghost" onClick={refreshAll} disabled={loading}>
                Refresh List
              </button>
            </div>

            {activityView === "transactions" ? (
              <div className="table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>ID</th>
                      <th>Type</th>
                      <th>From → To</th>
                      <th>Amount</th>
                      <th>Channel</th>
                      <th>Status</th>
                      <th>Category</th>
                      <th>Reason</th>
                    </tr>
                  </thead>
                  <tbody>
                    {transactions.map((tx) => (
                      <tr key={tx.transactionId}>
                        <td className="mono">{tx.transactionId}</td>
                        <td>{tx.operation}</td>
                        <td className="mono">
                          {tx.source || "External"} → {tx.destination || "External"}
                        </td>
                        <td className="mono">{formatInr(tx.amount)}</td>
                        <td>{tx.channel}</td>
                        <td><OutcomeBadge value={tx.status} /></td>
                        <td className="mono">{tx.errorCategory || "-"}</td>
                        <td className="mono">{tx.reason || "-"}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            ) : (
              <div className="table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>Audit #</th>
                      <th>Tx ID</th>
                      <th>Operation</th>
                      <th>Outcome</th>
                      <th>Reason</th>
                      <th>Time</th>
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
                        <td className="mono">{a.elapsedMs} ms</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </div>

          <div className="card">
            <div className="section-head">
              <h2>SQL Reports</h2>
              <button className="btn btn-primary" onClick={loadReports} disabled={loading}>
                Run Reports
              </button>
            </div>
            <div className="filter-bar-simple">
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
                Until (UTC)
                <input
                  type="date"
                  value={reportFilter.until}
                  onChange={(e) => setReportFilter({ ...reportFilter, until: e.target.value })}
                />
              </label>
              <label>
                Min Txns
                <input
                  type="number"
                  min="0"
                  value={reportFilter.threshold}
                  onChange={(e) =>
                    setReportFilter({ ...reportFilter, threshold: Number(e.target.value || 0) })
                  }
                />
              </label>
            </div>

            {reportsData && (
              <div className="reports-list">
                {Object.entries(reportsData.reports).map(([name, table]) => (
                  <div key={name} className="report-block">
                    <div className="section-head">
                      <h3>{REPORT_LABELS[name] || name}</h3>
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
                            table.rows.slice(0, 20).map((row, idx) => (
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
              </div>
            )}

            {plansData && (
              <div className="plans-toggle">
                <button
                  type="button"
                  className="btn btn-ghost"
                  onClick={() => setShowPlans((prev) => !prev)}
                >
                  {showPlans ? "Hide EXPLAIN Query Plans" : "Show EXPLAIN (ANALYZE, BUFFERS) Query Plans"}
                </button>
                {showPlans && (
                  <div className="plans-container">
                    {Object.entries(plansData.reports).map(([name, table]) => (
                      <div key={name} className="plan-block">
                        <h4>{REPORT_LABELS[name] || name}</h4>
                        <pre className="plan-pre">{table.rows.map((r) => r[0]).join("\n")}</pre>
                      </div>
                    ))}
                  </div>
                )}
              </div>
            )}
          </div>
        </section>
      )}
    </div>
  );
}
