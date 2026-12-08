#!/usr/bin/env bash
# End-to-end walk through the API against a running stack (docker compose up -d --build).
# Usage: demo/demo.sh [base-url]        default: http://localhost:8084
# Needs only bash and curl. Amounts are minor units (cents): 10000 = 100.00 EUR.
set -euo pipefail
BASE="${1:-http://localhost:8084}"

BODY=""
STATUS=""
HEADERS=""
call() { # call METHOD PATH [JSON] [IDEMPOTENCY-KEY]
  local method="$1" path="$2" json="${3:-}" key="${4:-}" out
  local args=(-s -X "$method" "$BASE$path" -H 'Content-Type: application/json' -D - -w '\n%{http_code}')
  [ -n "$json" ] && args+=(-d "$json")
  [ -n "$key" ] && args+=(-H "Idempotency-Key: $key")
  out="$(curl "${args[@]}")"
  STATUS="$(printf '%s' "$out" | tail -n1)"
  HEADERS="$(printf '%s' "$out" | sed -n '1,/^\r\{0,1\}$/p')"
  BODY="$(printf '%s' "$out" | sed '1,/^\r\{0,1\}$/d' | sed '$d')"
}
field() { printf '%s' "$BODY" | sed -n "s/.*\"$1\":\"\{0,1\}\([^\",}]*\)\"\{0,1\}.*/\1/p" | head -n1; }
header() { printf '%s' "$HEADERS" | tr -d '\r' | sed -n "s/^$1: //Ip" | head -n1; }
problem() { printf '%s' "$BODY" | sed -n 's/.*"type":"[^"]*#\([a-z-]*\)".*/\1/p'; }
open_account() { # open_account NAME TYPE CURRENCY [SHARDS]
  call POST /accounts "{\"name\":\"$1\",\"type\":\"$2\",\"currency\":\"$3\",\"balanceShards\":${4:-1}}"
  [ "$STATUS" = 201 ] || { echo "open account failed: $STATUS $BODY" >&2; exit 1; }
  field id
}
transfer_json() { echo "{\"fromAccountId\":\"$1\",\"toAccountId\":\"$2\",\"amount\":$3,\"currency\":\"$4\"}"; }
balance() {
  call GET "/accounts/$1/balance"
  echo "ledger=$(field ledgerBalance) available=$(field availableBalance)"
}
key() { printf 'demo-%s-%s' "$1" "$(date +%s%N)"; }
step() { printf '\n== %s\n' "$1"; }

step "1. Accounts"
FUNDING=$(open_account "funding EUR" SYSTEM EUR)
ALICE=$(open_account "alice" CUSTOMER EUR)
MERCHANT=$(open_account "merchant (hot, 8 shards)" CUSTOMER EUR 8)
BOB=$(open_account "bob" CUSTOMER USD)
echo "funding=$FUNDING (SYSTEM, may go negative)"
echo "alice=$ALICE merchant=$MERCHANT bob(USD)=$BOB"

step "2. Fund alice with 100.00 EUR from the system account"
call POST /transfers "$(transfer_json "$FUNDING" "$ALICE" 10000 EUR)" "$(key fund)"
echo "POST /transfers -> $STATUS; alice $(balance "$ALICE")"

step "3. Idempotent transfer: alice pays merchant 25.00"
K=$(key pay)
call POST /transfers "$(transfer_json "$ALICE" "$MERCHANT" 2500 EUR)" "$K"
FIRST_ID=$(field id); echo "first   -> $STATUS transfer=$FIRST_ID Idempotent-Replayed=$(header Idempotent-Replayed)"
call POST /transfers "$(transfer_json "$ALICE" "$MERCHANT" 2500 EUR)" "$K"
echo "replay  -> $STATUS transfer=$(field id) Idempotent-Replayed=$(header Idempotent-Replayed)"
call POST /transfers "$(transfer_json "$ALICE" "$MERCHANT" 9900 EUR)" "$K"
echo "same key, different body -> $STATUS $(problem)"
echo "alice $(balance "$ALICE")  (debited once)"

step "4. Two-phase: hold 40.00, then capture 30.00"
call POST /holds "{\"payerAccountId\":\"$ALICE\",\"payeeAccountId\":\"$MERCHANT\",\"amount\":4000,\"currency\":\"EUR\",\"expiresInSeconds\":600}" "$(key hold)"
HOLD=$(field id); echo "authorise -> $STATUS hold=$HOLD; alice $(balance "$ALICE")"
call POST "/holds/$HOLD/capture" '{"amount":3000}'
echo "capture 3000 -> $STATUS status=$(field status); alice $(balance "$ALICE")  (unused 10.00 released)"

step "5. Rejections are RFC 7807 problems"
call POST /transfers "$(transfer_json "$ALICE" "$BOB" 100 EUR)" "$(key fx)"
echo "EUR -> USD account      -> $STATUS $(problem)"
call POST /transfers "$(transfer_json "$ALICE" "$MERCHANT" 999999 EUR)" "$(key nsf)"
echo "more than available     -> $STATUS $(problem)"
call POST /transfers "$(transfer_json "$ALICE" "$MERCHANT" 100 EUR)"
echo "no Idempotency-Key      -> $STATUS $(problem)"

step "6. Correction by reversal (the journal is append-only)"
call POST "/transfers/$FIRST_ID/reversal"
echo "reverse $FIRST_ID -> $STATUS status=$(field status); alice $(balance "$ALICE")"
call POST "/transfers/$FIRST_ID/reversal"
echo "reverse again -> $STATUS $(problem)"

step "7. Statement (keyset pagination, newest first)"
call GET "/accounts/$ALICE/statement?limit=3"
printf '%s' "$BODY" | grep -o '"kind":"[A-Z_]*","amount":-\{0,1\}[0-9]*' | sed 's/"kind":"\([A-Z_]*\)","amount":\(.*\)/  \1 \2/'
echo "  nextCursor=$(field nextCursor)"

step "8. Reconciliation"
call POST /reconciliation/run
echo "POST /reconciliation/run -> $STATUS status=$(field status) accountsChecked=$(field accountsChecked) discrepancies=$(field discrepancyCount)"
