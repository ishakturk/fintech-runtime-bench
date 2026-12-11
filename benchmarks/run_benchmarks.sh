#!/usr/bin/env bash
set -euo pipefail

# Cross-platform Linux/macOS/CI benchmark runner mirroring run_benchmarks.ps1
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RESULTS_ROOT="${REPO_ROOT}/results/raw"
mkdir -p "${RESULTS_ROOT}"

STACKS="${STACKS:-java-8-spring java-21-spring java-25-spring go-service rust-service}"
PROFILES="${PROFILES:-512m_1vcpu 2g_2vcpu}"
STEADY_RUNS="${STEADY_RUNS:-3}"
W1_RATE="${W1_RATE:-150}"
W5_MESSAGES="${W5_MESSAGES:-200000}"

profile_for() {
  case "$1" in
    java-8-spring)  echo "java8" ;;
    java-21-spring) echo "java21" ;;
    java-25-spring) echo "java25" ;;
    go-service)     echo "go" ;;
    rust-service)   echo "rust" ;;
  esac
}

wait_healthy() {
  local timeout="${1:-60}"
  local start_ms
  start_ms=$(date +%s%3N)
  local end_s=$(( $(date +%s) + timeout ))
  while [ "$(date +%s)" -lt "$end_s" ]; do
    if curl -sf http://127.0.0.1:8080/health >/dev/null 2>&1; then
      local now_ms
      now_ms=$(date +%s%3N)
      echo $(( now_ms - start_ms ))
      return 0
    fi
    sleep 0.1
  done
  echo "-1"
  return 1
}

reset_state() {
  docker exec frb-postgres psql -U fintech -d fintech -c \
    "TRUNCATE TABLE outbox_events, ledger_entries, transfers RESTART IDENTITY CASCADE; DELETE FROM accounts WHERE account_type = 'CUSTOMER';" >/dev/null
  docker exec frb-redis redis-cli FLUSHALL >/dev/null
}

start_sampler() {
  local container="$1"
  local out_csv="$2"
  echo "timestamp_ms,cpu_pct,mem_mib,mem_limit_mib,mem_pct" > "${out_csv}"
  (
    while true; do
      local ts line
      ts=$(date +%s%3N)
      line=$(docker stats --no-stream --format "{{.CPUPerc}},{{.MemUsage}},{{.MemPerc}}" "${container}" 2>/dev/null || true)
      if [ -n "${line}" ]; then
        python3 -c '
import re, sys
ts, line = sys.argv[1], sys.argv[2]
parts = line.split(",")
cpu = parts[0].replace("%","").strip()
u, l = [x.strip() for x in parts[1].split("/")]
def mib(s):
    m = re.match(r"([\d\.]+)(GiB|MiB|KiB)", s)
    if not m: return 0.0
    v, unit = float(m.group(1)), m.group(2)
    return round(v*1024 if unit=="GiB" else (v if unit=="MiB" else v/1024), 2)
mp = parts[2].replace("%","").strip()
print(f"{ts},{cpu},{mib(u)},{mib(l)},{mp}")
' "${ts}" "${line}" >> "${out_csv}"
      fi
      sleep 1
    done
  ) &
  echo $!
}

echo "=== Capturing Hardware Environment ==="
python3 -c '
import datetime, json, os, platform, subprocess, sys
cpu = platform.processor() or "unknown"
try:
    for line in open("/proc/cpuinfo"):
        if line.startswith("model name"):
            cpu = line.split(":",1)[1].strip(); break
except Exception:
    pass
ram_gb = 0.0
try:
    for line in open("/proc/meminfo"):
        if line.startswith("MemTotal:"):
            ram_gb = round(int(line.split()[1]) / (1024*1024), 2); break
except Exception:
    pass
info = {
    "timestamp_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
    "git_sha": subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip(),
    "os": f"{platform.system()} {platform.release()}",
    "cpu_model": cpu,
    "cpu_threads": os.cpu_count(),
    "total_ram_gb": ram_gb,
    "docker_server": subprocess.check_output(["docker", "info", "--format", "{{.ServerVersion}}"], text=True).strip(),
    "steady_runs": int(os.environ.get("STEADY_RUNS", "3")),
    "w1_rate": int(os.environ.get("W1_RATE", "150")),
    "w5_messages": int(os.environ.get("W5_MESSAGES", "200000")),
}
open(sys.argv[1], "w").write(json.dumps(info, indent=2))
' "${RESULTS_ROOT}/environment.json"

docker build -t frb-bench-tools -f "${REPO_ROOT}/benchmarks/Dockerfile.tools" "${REPO_ROOT}/benchmarks"
docker compose -f "${REPO_ROOT}/infra/docker-compose.yml" up -d postgres redis redpanda redpanda-init sanctions-init prometheus grafana
echo "=== Waiting for Postgres, Redis, Redpanda & Sanctions Seed ==="
for i in $(seq 1 60); do
  if docker exec frb-postgres pg_isready -U fintech -d fintech >/dev/null 2>&1 \
     && docker exec frb-redis redis-cli ping >/dev/null 2>&1 \
     && [ "$(docker inspect -f '{{.State.Status}}' frb-sanctions-init 2>/dev/null || echo running)" = "exited" ] \
     && [ "$(docker inspect -f '{{.State.Status}}' frb-redpanda-init 2>/dev/null || echo running)" = "exited" ]; then
    break
  fi
  sleep 2
done

META_JSON="{}"

for stack in ${STACKS}; do
  profile=$(profile_for "${stack}")
  container="frb-${stack}"
  echo "=== Building ${stack} ==="
  t0=$(date +%s)
  docker compose -f "${REPO_ROOT}/infra/docker-compose.yml" -f "${REPO_ROOT}/infra/docker-compose.services.yml" --profile "${profile}" build "${stack}"
  t1=$(date +%s)
  build_sec=$(( t1 - t0 ))
  img_id=$(docker compose -f "${REPO_ROOT}/infra/docker-compose.yml" -f "${REPO_ROOT}/infra/docker-compose.services.yml" --profile "${profile}" images -q "${stack}" | head -n 1)
  img_bytes=$(docker image inspect "${img_id}" --format "{{.Size}}")
  img_mb=$(python3 -c "print(round(${img_bytes}/(1024*1024), 2))")
  loc=$(find "${REPO_ROOT}/services/${stack}" -type f \( -name '*.java' -o -name '*.go' -o -name '*.rs' \) -exec cat {} + | wc -l)

  # 256MB survival test
  reset_state
  SERVICE_CPUS=1.0 SERVICE_MEM=256m APP_MODE=api RISK_VELOCITY_LIMIT=1000000 \
    docker compose -f "${REPO_ROOT}/infra/docker-compose.yml" -f "${REPO_ROOT}/infra/docker-compose.services.yml" --profile "${profile}" up -d --force-recreate --no-deps "${stack}"
  survive_ms=$(wait_healthy 45 || echo "-1")
  survived="false"
  [ "${survive_ms}" != "-1" ] && survived="true"
  docker compose -f "${REPO_ROOT}/infra/docker-compose.yml" -f "${REPO_ROOT}/infra/docker-compose.services.yml" --profile "${profile}" rm -sf "${stack}" >/dev/null

  META_JSON=$(python3 -c "import json,sys; d=json.loads(sys.argv[1]); d[sys.argv[2]]={'build_seconds':int(sys.argv[3]),'image_size_mb':float(sys.argv[4]),'source_loc':int(sys.argv[5]),'survived_256mb':sys.argv[6]=='true','startup_256mb_ms':int(sys.argv[7])}; print(json.dumps(d,indent=2))" \
    "${META_JSON}" "${stack}" "${build_sec}" "${img_mb}" "${loc}" "${survived}" "${survive_ms}")

  for budget in ${PROFILES}; do
    if [ "${budget}" = "512m_1vcpu" ]; then
      export SERVICE_CPUS="1.0" SERVICE_MEM="512m"
    else
      export SERVICE_CPUS="2.0" SERVICE_MEM="2g"
    fi
    export APP_MODE="api" RISK_VELOCITY_LIMIT="1000000"
    out_dir="${RESULTS_ROOT}/${budget}/${stack}"
    mkdir -p "${out_dir}"
    chmod -R 777 "${out_dir}"

    # Cold start 3x
    cs_vals=()
    for i in 1 2 3; do
      docker compose -f "${REPO_ROOT}/infra/docker-compose.yml" -f "${REPO_ROOT}/infra/docker-compose.services.yml" --profile "${profile}" rm -sf "${stack}" >/dev/null
      c0=$(date +%s%3N)
      docker compose -f "${REPO_ROOT}/infra/docker-compose.yml" -f "${REPO_ROOT}/infra/docker-compose.services.yml" --profile "${profile}" up -d --no-deps "${stack}" >/dev/null
      wait_healthy 60 >/dev/null
      c1=$(date +%s%3N)
      cs_vals+=($(( c1 - c0 )))
    done
    python3 -c "import json,sys; v=sorted(int(x) for x in sys.argv[2:]); open(sys.argv[1],'w').write(json.dumps({'runs_ms':v,'median_ms':v[len(v)//2]},indent=2))" "${out_dir}/cold_start.json" "${cs_vals[@]}"

    # W2: Payday Spike
    reset_state
    docker compose -f "${REPO_ROOT}/infra/docker-compose.yml" -f "${REPO_ROOT}/infra/docker-compose.services.yml" --profile "${profile}" up -d --force-recreate --no-deps "${stack}" >/dev/null
    wait_healthy 60 >/dev/null
    spid=$(start_sampler "${container}" "${out_dir}/w2_stats.csv")
    docker run --rm --network frb-net -v "${REPO_ROOT}/benchmarks/k6:/scripts:ro" -v "${out_dir}:/results" \
      -e SERVICE_URL=http://payment-service:8080 -e BURST_RATE=120 -e SUMMARY_OUT=/results/w2_summary.json \
      grafana/k6:0.55.0 run /scripts/w2_cold_start_spike.js || true
    kill "${spid}" 2>/dev/null || true

    # W1: Steady Mixed Traffic (wait for healthy before starting)
    wait_healthy 60 >/dev/null || true
    for run in $(seq 1 "${STEADY_RUNS}"); do
      reset_state
      spid=$(start_sampler "${container}" "${out_dir}/w1_run${run}_stats.csv")
      docker run --rm --network frb-net -v "${REPO_ROOT}/benchmarks/k6:/scripts:ro" -v "${out_dir}:/results" \
        -e SERVICE_URL=http://payment-service:8080 -e TARGET_RATE="${W1_RATE}" -e SUMMARY_OUT="/results/w1_run${run}_summary.json" \
        grafana/k6:0.55.0 run /scripts/w1_steady_payments.js || true
      kill "${spid}" 2>/dev/null || true
      curl -sf http://127.0.0.1:8080/metrics > "${out_dir}/w1_run${run}_metrics.prom" || true
    done

    # W3: Hot-Account Contention
    reset_state
    spid=$(start_sampler "${container}" "${out_dir}/w3_stats.csv")
    docker run --rm --network frb-net -v "${REPO_ROOT}/benchmarks/k6:/scripts:ro" -v "${out_dir}:/results" \
      -e SERVICE_URL=http://payment-service:8080 -e TARGET_RATE=100 -e SUMMARY_OUT=/results/w3_summary.json \
      grafana/k6:0.55.0 run /scripts/w3_hot_account_contention.js || true
    kill "${spid}" 2>/dev/null || true

    # W4: EOD Reconciliation (100k entries)
    reset_state
    docker run --rm --network frb-net frb-bench-tools seed_ledger.py --dsn postgresql://fintech:fintech@postgres:5432/fintech --transfers 33500
    spid=$(start_sampler "${container}" "${out_dir}/w4_stats.csv")
    docker run --rm --network frb-net -v "${REPO_ROOT}/benchmarks/k6:/scripts:ro" -v "${out_dir}:/results" \
      -e SERVICE_URL=http://payment-service:8080 -e MAX_ENTRIES=100000 -e ITERATIONS=8 -e SUMMARY_OUT=/results/w4_summary.json \
      grafana/k6:0.55.0 run /scripts/w4_eod_reconciliation.js || true
    kill "${spid}" 2>/dev/null || true
    curl -sf http://127.0.0.1:8080/metrics > "${out_dir}/w4_metrics.prom" || true

    # W5: Redpanda Async Clearing Drain
    docker compose -f "${REPO_ROOT}/infra/docker-compose.yml" -f "${REPO_ROOT}/infra/docker-compose.services.yml" --profile "${profile}" rm -sf "${stack}" >/dev/null
    docker exec frb-redpanda rpk topic delete payments.clearing.in --brokers redpanda:9092 >/dev/null 2>&1 || true
    docker exec frb-redpanda rpk topic create payments.clearing.in --brokers redpanda:9092 --partitions 6 --replicas 1 >/dev/null
    docker run --rm --network frb-net frb-bench-tools w5_kafka_drain.py --seed --brokers redpanda:9092 --count "${W5_MESSAGES}"

    APP_MODE=consumer KAFKA_GROUP_ID="clearing-${stack}-${budget}-$(date +%s)" \
      docker compose -f "${REPO_ROOT}/infra/docker-compose.yml" -f "${REPO_ROOT}/infra/docker-compose.services.yml" --profile "${profile}" up -d --force-recreate --no-deps "${stack}" >/dev/null
    spid=$(start_sampler "${container}" "${out_dir}/w5_stats.csv")
    docker run --rm --network frb-net -v "${out_dir}:/results" frb-bench-tools w5_kafka_drain.py \
      --monitor --service-url http://payment-service:8080 --count "${W5_MESSAGES}" --output /results/w5_drain.json || true
    kill "${spid}" 2>/dev/null || true

    docker compose -f "${REPO_ROOT}/infra/docker-compose.yml" -f "${REPO_ROOT}/infra/docker-compose.services.yml" --profile "${profile}" rm -sf "${stack}" >/dev/null
  done
done

echo "${META_JSON}" > "${RESULTS_ROOT}/build_and_survival.json"
echo "=== Done! Raw results saved in ${RESULTS_ROOT} ==="
