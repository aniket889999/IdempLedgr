import http from "k6/http";
import { check, fail } from "k6";
import exec from "k6/execution";
import { Counter, Trend } from "k6/metrics";

const base = __ENV.BASE_URL || "http://127.0.0.1:8080";
const iterations = 1000;
const clientId = "00000000-0000-0000-0000-000000000701";
const accepted = new Counter("payments_accepted");
const latency = new Trend("payment_post_duration", true);

export const options = {
  scenarios: {
    payments: { executor: "shared-iterations", vus: 20, iterations, maxDuration: "1m" },
  },
  thresholds: {
    checks: ["rate==1"],
    http_req_failed: ["rate==0"],
    payments_accepted: ["count==1000"],
  },
};

export function setup() {
  const response = http.get(base + "/demo/state");
  if (response.status !== 200) fail("Start IdempLedgr with demo mode enabled");
  const demo = response.json();
  if (demo.accounts.length !== 10 || !demo.ledger.healthy) fail("Expected ten demo accounts and a healthy ledger");
  return {
    accounts: demo.accounts.map(account => account.id),
    total: demo.ledger.totalPaise,
    runId: String(Date.now()) + "-" + Math.random().toString(36).slice(2),
  };
}

export default function (data) {
  const index = exec.scenario.iterationInTest;
  const fields = JSON.stringify({
    senderAccountId: data.accounts[index % data.accounts.length],
    recipientReference: "load-test-recipient",
  });
  const payload = fields.slice(0, -1) + ',"amountPaise":25}';
  const response = http.post(base + "/payments", payload, { headers: {
    "Content-Type": "application/json",
    "X-Client-Id": clientId,
    "Idempotency-Key": data.runId + "-" + index,
  } });
  latency.add(response.timings.duration);
  if (check(response, { "payment committed with HTTP 201": result => result.status === 201 })) {
    accepted.add(1);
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
  const results = {
    iterations: run.metrics.iterations?.values.count,
    accepted: run.metrics.payments_accepted?.values.count,
    acceptedPerSecond: run.metrics.payments_accepted?.values.rate,
    p95PostMillis: run.metrics.payment_post_duration?.values["p(95)"],
    checks: run.metrics.checks?.values,
    httpFailures: run.metrics.http_req_failed?.values.passes,
    durationMillis: run.state.testRunDurationMs,
  };
  const summary = JSON.stringify(results, null, 2) + "\n";
  const output = { stdout: summary };
  if (__ENV.SUMMARY_PATH) output[__ENV.SUMMARY_PATH] = summary;
  return output;
}
