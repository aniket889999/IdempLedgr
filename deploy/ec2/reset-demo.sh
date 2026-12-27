#!/usr/bin/env bash
# Deletes every demo payment and starts again with full balances. The site is down for under a minute.
set -eu
dc="$(cd "$(dirname "$0")" && pwd)/dc.sh"
"$dc" stop ledger bank
"$dc" exec -T postgres dropdb -U postgres --force --if-exists idempledgr
"$dc" exec -T postgres createdb -U postgres idempledgr
"$dc" up -d --wait bank ledger
"$(dirname "$0")/bank-online.sh"
