#!/usr/bin/env bash
# Starts PostgreSQL, the simulated bank, the bank proxy and the ledger in one container.
# Render starts every container from the image, so each start has a clean database and new secrets.
# If one part stops, the container stops and Render starts it again.
set -euo pipefail

java_options=(-XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xss512k -XX:ReservedCodeCacheSize=48m)
# The free server is slow, so a request may wait longer than usual for a database connection.
# As an environment variable, Spring would read this name as "connection" and open the pool too early.
wait_longer=--spring.datasource.hikari.connection-timeout=15000
export SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:5432/idempledgr SPRING_DATASOURCE_USERNAME=postgres

run_bank() {
  SERVER_PORT=8081 SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=12 \
    exec java "${java_options[@]}" -Xmx48m "$@" -jar /apps/bank/app.jar "$wait_longer"
}

run_ledger() {
  # Visitors reach Render through Cloudflare, which puts each visitor's address in CF-Connecting-IP.
  # Only the web pages and the API are public. Health and metrics stay on a private port.
  IDEMPLEDGR_DEMO_ENABLED=true IDEMPLEDGR_RATE_LIMIT_ENABLED=true \
  IDEMPLEDGR_ROLES_DEMO=REVIEW,UPLOAD IDEMPLEDGR_ROLES_REVIEWER=REVIEW,APPROVE \
  IDEMPLEDGR_BANK_BASE_URL=http://127.0.0.1:8666 \
  IDEMPLEDGR_OUTBOX_WORKERS=10 IDEMPLEDGR_RESOLVER_WORKERS=8 \
  IDEMPLEDGR_OUTBOX_POLL_INTERVAL=500ms IDEMPLEDGR_RESOLVER_POLL_INTERVAL=2s \
  SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=12 SERVER_FORWARD_HEADERS_STRATEGY=native \
  SERVER_TOMCAT_REMOTEIP_REMOTE_IP_HEADER=CF-Connecting-IP \
  SERVER_PORT="${PORT:-10000}" MANAGEMENT_SERVER_PORT=8079 MANAGEMENT_SERVER_ADDRESS=127.0.0.1 \
    exec java "${java_options[@]}" -Xmx112m "$@" -jar /apps/ledger/app.jar "$wait_longer"
}

new_secrets() {
  local key
  key="$(openssl genpkey -algorithm ed25519)"
  bank_private_key="$(openssl pkey -outform DER <<< "$key" | openssl base64 -A)"
  export IDEMPLEDGR_BANK_SETTLEMENT_PUBLIC_KEY IDEMPLEDGR_DEMO_CLIENT_TOKEN
  export IDEMPLEDGR_OPERATORS_DEMO IDEMPLEDGR_OPERATORS_REVIEWER
  IDEMPLEDGR_BANK_SETTLEMENT_PUBLIC_KEY="$(openssl pkey -pubout -outform DER <<< "$key" | openssl base64 -A)"
  IDEMPLEDGR_DEMO_CLIENT_TOKEN="$(openssl rand -hex 32)"
  IDEMPLEDGR_OPERATORS_DEMO="$(openssl rand -hex 32)"
  IDEMPLEDGR_OPERATORS_REVIEWER="$(openssl rand -hex 32)"
}

start_database() {
  # The data is thrown away on every start, so waiting for the disk would gain nothing.
  postgres -c listen_addresses=127.0.0.1 -c shared_buffers=32MB -c max_connections=35 \
    -c fsync=off -c synchronous_commit=off -c full_page_writes=off &
  until pg_isready -q -h 127.0.0.1; do sleep 0.2; done
}

if [ "${1:-}" = prepare ]; then
  initdb -A trust -U postgres > /dev/null
  start_database
  createdb -h 127.0.0.1 -U postgres idempledgr
  new_secrets
  # Each application starts once and exits, which records what it loads.
  (run_bank -XX:AOTCacheOutput=/apps/bank/app.aot -Dspring.context.exit=onRefresh)
  (run_ledger -XX:AOTCacheOutput=/apps/ledger/app.aot -Dspring.context.exit=onRefresh)
  ls /apps/bank/app.aot /apps/ledger/app.aot
  # Keep the tables but no accounts, tokens or payments: the ledger adds its demo data at every start.
  pg_ctl stop -m fast
  exit 0
fi

new_secrets
start_database
(export BANK_SIMULATOR_SETTLEMENT_PRIVATE_KEY="$bank_private_key"; run_bank -XX:AOTCache=/apps/bank/app.aot) &
toxiproxy -host 127.0.0.1 -config /apps/toxiproxy.json &
(run_ledger -XX:AOTCache=/apps/ledger/app.aot) &

# Visitors share the bank switch, so set it back to Online every 15 minutes.
while sleep 900; do
  { exec 3<> /dev/tcp/127.0.0.1/8474 \
    && printf 'POST /reset HTTP/1.0\r\nHost: localhost\r\nContent-Length: 0\r\n\r\n' >&3; exec 3>&-; } 2> /dev/null || true
done &

wait -n
exit 1
