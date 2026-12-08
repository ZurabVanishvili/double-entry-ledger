#!/usr/bin/env bash
# Crash test: kill the app container (or PostgreSQL) with SIGKILL in the middle of a transfer load, restart it,
# resolve every request whose outcome the client never learned by retrying it with its Idempotency-Key, then check
# the invariants and run reconciliation. Expects a fresh stack (bench/run.sh crash starts one).
#
# Usage: bench/crash-test.sh <app|postgres> [out.json]
set -euo pipefail
cd "$(dirname "$0")/.."

target="${1:?usage: bench/crash-test.sh <app|postgres> [out.json]}"
out="${2:-bench/out/crash-$target.json}"
base="http://localhost:8084"
dir="bench/tmp/crash-$target"
mkdir -p "$dir" "$(dirname "$out")"
psql_q() { docker compose exec -T postgres psql -U "${POSTGRES_USER:-ledger}" -d "${POSTGRES_DB:-ledger}" -tAc "$1"; }

java bench/tools/CrashLoad.java setup "$base" 200 "$dir"
transfers_before=$(psql_q "select count(*) from transfers")

java bench/tools/CrashLoad.java load "$base" 20 32 "$dir" &
load_pid=$!
sleep 8
echo "[crash] docker kill --signal KILL ledger-$target-1"
docker kill --signal KILL "ledger-$target-1" >/dev/null
sleep 2
docker compose up -d --wait "$target" >/dev/null 2>&1
if [ "$target" = "postgres" ]; then
  docker compose up -d --wait app >/dev/null 2>&1
fi
echo "[crash] $target restarted"
wait "$load_pid"

java bench/tools/CrashLoad.java resolve "$base" "$dir"

transfers_after=$(psql_q "select count(*) from transfers")
nonzero_currencies=$(psql_q "select count(*) from (select currency from postings group by currency having sum(amount) <> 0) x")
negative_customer_rows=$(psql_q "select count(*) from account_balances where account_type = 'CUSTOMER' and balance - reserved < 0")
unbalanced_transactions=$(psql_q "select count(*) from (select transaction_id from postings group by transaction_id having sum(amount) <> 0) x")
duplicate_keys=$(psql_q "select count(*) from (select key from idempotency_keys group by key having count(*) > 1) x")
recon=$(curl -fsS -X POST "$base/reconciliation/run")
recon_status=$(printf '%s' "$recon" | sed -n 's/.*"status":"\([A-Z]*\)".*/\1/p')
recon_discrepancies=$(printf '%s' "$recon" | sed -n 's/.*"discrepancyCount":\([0-9]*\).*/\1/p')

cat > "$out" <<EOF
{"target":"$target","killSignal":"SIGKILL","loadSeconds":20,"threads":32,"killAfterSeconds":8,
 "load":$(cat "$dir/load.json"),
 "resolve":$(cat "$dir/resolve.json"),
 "transfersCommittedDuringTest":$((transfers_after - transfers_before)),
 "checks":{"currenciesNotNettingToZero":$nonzero_currencies,"negativeCustomerRows":$negative_customer_rows,
           "unbalancedTransactions":$unbalanced_transactions,"duplicateIdempotencyKeys":$duplicate_keys,
           "reconciliationStatus":"$recon_status","reconciliationDiscrepancies":$recon_discrepancies}}
EOF
echo "[crash] wrote $out"
cat "$out"
