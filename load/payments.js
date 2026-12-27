import http from "k6/http";
import { check, fail, sleep } from "k6";
import exec from "k6/execution";
import { Counter, Trend } from "k6/metrics";

const base = __ENV.BASE_URL || "http://127.0.0.1:8080";
const iterations = 1000;
const virtualUsers = 20;
const paymentsPerUser = iterations / virtualUsers;
const settlementWaitMs = 30_000;
const statusBatchSize = 5;
const submitted = new Counter("payment_submissions");
const accepted = new Counter("payments_accepted");
const settled = new Counter("payments_settled");
const latency = new Trend("payment_post_duration", true);
const firstPost = new Trend("payment_batch_post_start", true);
const lastAcceptance = new Trend("payment_batch_acceptance_end", true);
const settlementTime = new Trend("payment_settlement_time", true);

export const options = {
  scenarios: {
    payments: { executor: "per-vu-iterations", vus: virtualUsers, iterations: 1, maxDuration: "2m" },
  },
  thresholds: {
    checks: ["rate==1"],
    http_req_failed: ["rate==0"],
    payments_accepted: ["count==1000"],
    payments_settled: ["count==1000"],
  },
};

export function setup() {
  const login = http.post(base + "/demo/session",
    JSON.stringify({ username: "customer", password: __ENV.CUSTOMER_PASSWORD || "customer-demo" }),
    { headers: { "Content-Type": "application/json" } });
  if (login.status !== 200) fail("Start IdempLedgr with demo mode enabled");
  const session = login.cookies.idempledgr_session[0].value;
  const clientHeaders = { Cookie: `idempledgr_session=${session}` };
  const response = http.get(base + "/demo/state", { headers: clientHeaders });
  if (response.status !== 200) fail("Start IdempLedgr with demo mode enabled");
  const demo = response.json();
  if (demo.accounts.length !== 10 || !demo.ledger.healthy) fail("Expected ten demo accounts and a healthy ledger");
  return {
    clientHeaders,
    accounts: demo.accounts.map(account => account.id),
    total: demo.ledger.totalPaise,
    runId: String(Date.now()) + "-" + Math.random().toString(36).slice(2),
  };
}

export default function (data) {
  // Keep the IDs returned to this virtual user for read-only status checks.
  const ids = [];
  const batch = exec.scenario.iterationInTest;
  const scenarioStart = exec.scenario.startTime;
  firstPost.add(Date.now() - scenarioStart);
  for (let offset = 0; offset < paymentsPerUser; offset++) {
    const index = offset * virtualUsers + batch;
    const payload = JSON.stringify({
      senderAccountId: data.accounts[(offset + batch) % data.accounts.length],
      recipientReference: "load-test-recipient",
      amountPaise: 25,
    });
    const response = http.post(base + "/payments", payload, { headers: {
      ...data.clientHeaders,
      "Content-Type": "application/json",
      "Idempotency-Key": data.runId + "-" + index,
    }, timeout: "5s" });
    submitted.add(1);
    latency.add(response.timings.duration);
    if (check(response, { "payment committed with HTTP 201": result => result.status === 201 })) {
      lastAcceptance.add(Date.now() - scenarioStart);
      accepted.add(1);
      ids.push(response.json("id"));
    }
  }
  waitForSettlement(ids, data.clientHeaders);
}

function waitForSettlement(ids, clientHeaders) {
  const deadline = Date.now() + settlementWaitMs;
  let outstanding = ids;
  while (outstanding.length > 0) {
    const next = [];
    for (let offset = 0; offset < outstanding.length; offset += statusBatchSize) {
      const remainingMs = deadline - Date.now();
      if (remainingMs <= 0) {
        fail(`Settlement exceeded ${settlementWaitMs} ms for ${next.length + outstanding.length - offset} accepted payments`);
      }
      const batch = outstanding.slice(offset, offset + statusBatchSize);
      const responses = http.batch(batch.map(id => ({
        method: "GET",
        url: `${base}/payments/${id}`,
        params: { headers: clientHeaders, timeout: `${Math.min(remainingMs, 2000)}ms`, tags: { name: "GET /payments/{id}" } },
      })));
      if (Date.now() > deadline) fail(`Settlement did not finish within ${settlementWaitMs} ms`);
      responses.forEach((response, index) => {
        const id = batch[index];
        if (response.status !== 200) fail(`Could not read ${id}: HTTP ${response.status}`);
        const details = response.json();
        const state = details.payment.state;
        if (state === "PENDING" || state === "UNKNOWN") {
          next.push(id);
          return;
        }
        if (state !== "PAID") fail(`Expected ${id} to become PAID, got ${state}`);
        const posting = details.history.find(entry => entry.type === "SETTLE");
        const millis = Date.parse(posting?.postedAt) - Date.parse(details.payment.createdAt);
        if (!Number.isFinite(millis) || millis < 0) fail(`Missing or invalid settlement timestamps for ${id}`);
        settlementTime.add(millis);
        settled.add(1);
      });
    }
    outstanding = next;
    if (outstanding.length > 0) sleep(Math.min(150, Math.max(0, deadline - Date.now())) / 1000);
  }
}

export function teardown(data) {
  const response = http.get(base + "/invariants");
  check(response, {
    "ledger total and invariants hold after load": result => {
      if (result.status !== 200) return false;
      const ledger = result.json();
      return ledger.healthy && ledger.totalPaise === data.total;
    },
  });
}

export function handleSummary(run) {
  const acceptedCount = run.metrics.payments_accepted?.values.count ?? 0;
  const acceptanceMillis = run.metrics.payment_batch_acceptance_end?.values.max
    - run.metrics.payment_batch_post_start?.values.min;
  const times = run.metrics.payment_settlement_time?.values;
  const results = {
    submissions: run.metrics.payment_submissions?.values.count ?? 0,
    accepted: acceptedCount,
    acceptedPerSecond: acceptanceMillis > 0 ? acceptedCount * 1000 / acceptanceMillis : null,
    p95PostMillis: run.metrics.payment_post_duration?.values["p(95)"],
    settled: run.metrics.payments_settled?.values.count ?? 0,
    medianSettlementMillis: times?.med ?? null,
    p95SettlementMillis: times?.["p(95)"] ?? null,
    slowestSettlementMillis: times?.max ?? null,
    checks: run.metrics.checks?.values,
    httpFailures: run.metrics.http_req_failed?.values.passes,
    durationMillis: run.state.testRunDurationMs,
  };
  const summary = JSON.stringify(results, null, 2) + "\n";
  const output = { stdout: summary };
  if (__ENV.SUMMARY_PATH) output[__ENV.SUMMARY_PATH] = summary;
  return output;
}
