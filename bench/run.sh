#!/usr/bin/env bash
# Reproducible benchmarks against the docker compose stack (project "ledger", app on :8084).
# Every group starts from a fresh stack (docker compose down -v; up --build) and leaves it down afterwards.
# Raw results go to bench/out/raw/*.json; bench/results.md is regenerated from them by bench/report.mjs.
#
# Usage: bench/run.sh [all|throughput|locking|asof|crash]...
#   throughput  uniform transfers + hot-account credits with 1/8/16/32 shards (Gatling, 3 runs each)
#   locking     contention: ordered vs unordered pessimistic vs optimistic (Gatling, 3 runs each)
#   asof        seed a large journal, balance-as-of latency with and without snapshots (3 runs each)
#   crash       SIGKILL the app, then PostgreSQL, mid-load; resolve, check invariants, reconcile
# Tunables (env): RUNS=3 WARMUP=10 DURATION=30 USERS=64 SEED_TXNS=5000000 SEED_DAYS=730
set -euo pipefail
cd "$(dirname "$0")/.."

RUNS="${RUNS:-3}"
WARMUP="${WARMUP:-10}"
DURATION="${DURATION:-30}"
USERS="${USERS:-64}"
SEED_TXNS="${SEED_TXNS:-5000000}"
SEED_DAYS="${SEED_DAYS:-730}"
SEED_CUSTOMERS="${SEED_CUSTOMERS:-10000}"
SEED_SYSTEMS="${SEED_SYSTEMS:-100}"
export POSTGRES_PASSWORD="${POSTGRES_PASSWORD:-bench-only}"
RAW=bench/out/raw
ROOT_NATIVE="$(pwd -W 2>/dev/null || pwd)" # absolute path the Gatling JVM understands (Windows or Linux)
mkdir -p "$RAW" bench/tmp

log() { printf '[bench %s] %s\n' "$(date -u +%H:%M:%S)" "$*"; }

machine_info() {
  local cpu="unknown" ram="unknown" os
  if command -v powershell.exe >/dev/null 2>&1; then
    cpu="$(powershell.exe -NoProfile -Command '(Get-CimInstance Win32_Processor).Name' | tr -d '\r' | xargs)"
    ram="$(powershell.exe -NoProfile -Command '[math]::Round((Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory/1GB,1)' | tr -d '\r' | xargs)"
    os="$(powershell.exe -NoProfile -Command '(Get-CimInstance Win32_OperatingSystem).Caption' | tr -d '\r' | xargs)"
  else
    cpu="$(grep -m1 'model name' /proc/cpuinfo | cut -d: -f2 | xargs)"
    ram="$(awk '/MemTotal/ {printf "%.1f", $2/1048576}' /proc/meminfo)"
    os="$(uname -sr)"
  fi
  cat > bench/out/machine.json <<EOF
{"date":"$(date -u +%Y-%m-%d)","cpu":"$cpu","logicalCpus":$(nproc),"ramGb":"$ram","os":"$os",
 "docker":"$(docker version --format '{{.Server.Version}}')",
 "dockerVmCpus":$(docker info --format '{{.NCPU}}'),"dockerVmMemoryGb":$(docker info --format '{{.MemTotal}}' | awk '{printf "%.1f", $1/1073741824}'),
 "limits":{"postgres":"6 CPUs, 2 GB, shared_buffers=512MB, synchronous_commit=on","app":"4 CPUs, 1 GB, -Xmx768m, Hikari pool 20"},
 "java":"$(java -version 2>&1 | head -1 | tr -d '"')","gatlingClient":"host JVM, -Xmx1g"}
EOF
}

stack_fresh() {
  log "fresh stack (LEDGER_CONCURRENCY_CONTROL=${1:-PESSIMISTIC_ORDERED})"
  docker compose down -v --remove-orphans >/dev/null 2>&1 || true
  LEDGER_CONCURRENCY_CONTROL="${1:-PESSIMISTIC_ORDERED}" docker compose up -d --build --wait >/dev/null 2>&1
}

stack_down() {
  docker compose down -v --remove-orphans >/dev/null 2>&1 || true
}

restart_app() {
  log "restart app with LEDGER_CONCURRENCY_CONTROL=$1"
  LEDGER_CONCURRENCY_CONTROL="$1" docker compose up -d --wait --force-recreate app >/dev/null 2>&1
}

gatling() { # gatling <label> <run> <extra -D args...>
  local label="$1" run="$2"
  shift 2
  ./mvnw -B -q -f bench/gatling/pom.xml gatling:test -Dgatling.simulationClass=ledger.bench.TransferSimulation \
    -DbaseUrl=http://localhost:8084 -Dusers="$USERS" -DwarmupSeconds="$WARMUP" -DdurationSeconds="$DURATION" \
    -DresultFile="$ROOT_NATIVE/$RAW/$label.run$run.json" "$@" 2>&1 | grep -E '^\[bench\] \{' || {
      echo "gatling run $label/$run failed" >&2
      return 1
    }
}

group_throughput() {
  stack_fresh
  for run in $(seq 1 "$RUNS"); do
    log "uniform run $run"
    gatling uniform "$run" -Dworkload=uniform -Daccounts=1000
  done
  for shards in 1 8 16 32; do
    for run in $(seq 1 "$RUNS"); do
      log "hot account, $shards shard(s), run $run"
      gatling "hot-shards-$shards" "$run" -Dworkload=hot -Daccounts=1000 -Dshards="$shards"
    done
  done
  stack_down
}

group_locking() {
  stack_fresh
  for strategy in PESSIMISTIC_ORDERED PESSIMISTIC_UNORDERED OPTIMISTIC; do
    restart_app "$strategy"
    for run in $(seq 1 "$RUNS"); do
      log "contention, $strategy, run $run"
      gatling "locking-$strategy" "$run" -Dworkload=contention -Daccounts=10
    done
  done
  stack_down
}

group_asof() {
  stack_fresh
  log "seeding $SEED_TXNS journal transactions over $SEED_DAYS days"
  local started=$SECONDS
  docker compose exec -T postgres psql -U ledger -d ledger -v txns="$SEED_TXNS" -v days="$SEED_DAYS" \
    -v customers="$SEED_CUSTOMERS" -v systems="$SEED_SYSTEMS" < bench/sql/seed-journal.sql > bench/tmp/seed.log
  local seed_seconds=$((SECONDS - started))
  local stats
  stats=$(grep -E '^ *[0-9]+ [|] +[0-9]+ [|] +[0-9]+ [|]' bench/tmp/seed.log | tail -n 1 | tr -d ' ')
  log "seeded in ${seed_seconds}s: $stats"
  local recon_started=$SECONDS
  local recon
  recon=$(curl -fsS -X POST http://localhost:8084/reconciliation/run)
  local recon_seconds=$((SECONDS - recon_started))
  local typical_avg
  typical_avg=$(docker compose exec -T postgres psql -U ledger -d ledger -tAc \
    "select round(avg(c)) from (select count(*) c from postings where account_id::text like '5eed0003-%' group by account_id) x")
  IFS='|' read -r postings heavy snapshots size <<< "$stats"
  cat > "$RAW/asof-dataset.json" <<EOF
{"journalTransactions":$SEED_TXNS,"postings":$postings,"days":$SEED_DAYS,"customers":$SEED_CUSTOMERS,"systems":$SEED_SYSTEMS,
 "heavyAccountPostings":$heavy,"typicalAccountPostingsAvg":$typical_avg,"snapshotRows":$snapshots,"postingsSize":"$size",
 "seedSeconds":$seed_seconds,"reconciliationSeconds":$recon_seconds,
 "reconciliationStatus":"$(printf '%s' "$recon" | sed -n 's/.*"status":"\([A-Z]*\)".*/\1/p')",
 "reconciliationAccountsChecked":$(printf '%s' "$recon" | sed -n 's/.*"accountsChecked":\([0-9]*\).*/\1/p')}
EOF
  cat "$RAW/asof-dataset.json"
  # the latency driver runs inside the compose network so Docker Desktop port forwarding is not measured
  local pwd_native
  pwd_native="$(pwd -W 2>/dev/null || pwd)"
  asof_driver() {
    MSYS_NO_PATHCONV=1 docker run --rm --network ledger_default -v "$pwd_native/bench:/bench" eclipse-temurin:21-jdk \
      java /bench/tools/AsOfBench.java http://app:8080 "$1" "$SEED_DAYS" "$SEED_CUSTOMERS" "/bench/out/raw/asof-$1.json" 500 300 "$RUNS"
  }
  log "balance asOf with snapshots"
  asof_driver with-snapshots
  log "balance asOf without snapshots (balance_snapshots truncated)"
  docker compose exec -T postgres psql -U ledger -d ledger -c "truncate balance_snapshots" >/dev/null
  asof_driver without-snapshots
  stack_down
}

group_crash() {
  for target in app postgres; do
    stack_fresh
    log "crash test: kill $target"
    bench/crash-test.sh "$target" "$RAW/crash-$target.json"
    stack_down
  done
}

trap stack_down EXIT # leave nothing running, also when a run fails
groups=("$@")
[ ${#groups[@]} -eq 0 ] && groups=(all)
[ "${groups[0]}" = all ] && groups=(throughput locking asof crash)
machine_info
for g in "${groups[@]}"; do
  log "=== $g"
  "group_$g"
done
node bench/report.mjs
log "bench/results.md regenerated"
