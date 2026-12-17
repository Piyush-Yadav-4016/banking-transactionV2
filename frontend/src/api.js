const API_BASE = import.meta.env.VITE_API_BASE || "";

async function requestJson(path, options = {}) {
  const response = await fetch(`${API_BASE}${path}`, {
    headers: {
      "Content-Type": "application/json",
      ...(options.headers || {}),
    },
    ...options,
  });

  const text = await response.text();
  let data = null;
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      throw new Error(`Invalid server response (${response.status})`);
    }
  }

  // Transaction endpoints return structured Result payloads even on REJECTED/CONFLICT/FAILED/UNRESOLVED.
  if (!response.ok && !(data && data.outcome)) {
    throw new Error(data?.error || `Request failed with status ${response.status}`);
  }
  return { status: response.status, data };
}

export const api = {
  health: () => requestJson("/api/health").then((r) => r.data),
  initDb: () => requestJson("/api/init", { method: "POST" }).then((r) => r.data),
  resetDemo: () => requestJson("/api/reset", { method: "POST" }).then((r) => r.data),
  accounts: () => requestJson("/api/accounts").then((r) => r.data.accounts),
  createCustomer: (payload) =>
    requestJson("/api/customers", { method: "POST", body: JSON.stringify(payload) }).then((r) => r.data),
  createAccount: (payload) =>
    requestJson("/api/accounts", { method: "POST", body: JSON.stringify(payload) }).then((r) => r.data),
  setAccountStatus: (accountId, active) =>
    requestJson("/api/accounts/status", {
      method: "POST",
      body: JSON.stringify({ accountId, active: String(active) }),
    }).then((r) => r.data),
  metrics: () => requestJson("/api/metrics").then((r) => r.data),
  transactions: (limit = 50) =>
    requestJson(`/api/transactions?limit=${limit}`).then((r) => r.data.transactions),
  audits: (limit = 50) =>
    requestJson(`/api/audits?limit=${limit}`).then((r) => r.data.audits),
  submitTransaction: (payload) =>
    requestJson("/api/transactions", {
      method: "POST",
      body: JSON.stringify(payload),
    }).then((r) => r.data),
  submitBatch: (payload) =>
    requestJson("/api/transactions/batch", {
      method: "POST",
      body: JSON.stringify(payload),
    }).then((r) => r.data),
  reports: ({ customer, from, until, threshold }) => {
    const query = new URLSearchParams({
      customer,
      from,
      until,
      threshold: String(threshold),
    });
    return requestJson(`/api/reports?${query}`).then((r) => r.data);
  },
  plans: ({ customer, from, until, threshold }) => {
    const query = new URLSearchParams({
      customer,
      from,
      until,
      threshold: String(threshold),
    });
    return requestJson(`/api/plans?${query}`).then((r) => r.data);
  },
};
