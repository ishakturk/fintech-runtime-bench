#!/usr/bin/env pwsh
<#
.SYNOPSIS
    Reproducible multi-profile, multi-run benchmark orchestrator for fintech-runtime-bench.
.DESCRIPTION
    Executes Cold Start (TTFT), 256MB Survival Check, W1-W4 (k6 open-model), and W5 (Redpanda 200k drain)
    across all 5 stacks under identical Docker cgroup budgets (512m/1vCPU and 2g/2vCPU).
#>
param(
    [string[]]$Stacks = @("java-8-spring", "java-21-spring", "java-25-spring", "go-service", "rust-service"),
    [string[]]$Profiles = @("512m_1vcpu", "2g_2vcpu"),
    [int]$SteadyRuns = 3,
    [int]$W1Rate = 150,
    [int]$W5Messages = 200000
)

$ErrorActionPreference = "Stop"
$RepoRoot = (Resolve-Path "$PSScriptRoot\..").Path
$ResultsRoot = Join-Path $RepoRoot "results\raw"
New-Item -ItemType Directory -Force -Path $ResultsRoot | Out-Null

$ProfileMap = @{
    "java-8-spring"  = "java8"
    "java-21-spring" = "java21"
    "java-25-spring" = "java25"
    "go-service"     = "go"
    "rust-service"   = "rust"
}

$BudgetMap = @{
    "512m_1vcpu" = @{ cpus = "1.0"; mem = "512m" }
    "2g_2vcpu"   = @{ cpus = "2.0"; mem = "2g" }
}

function Capture-Environment {
    $cpu = (Get-CimInstance Win32_Processor | Select-Object -First 1)
    $os  = (Get-CimInstance Win32_OperatingSystem)
    $dockerVer = (docker info --format "{{.ServerVersion}}" 2>$null)
    $gitSha = (git -C $RepoRoot rev-parse HEAD 2>$null)
    $envInfo = @{
        timestamp_utc = (Get-Date).ToUniversalTime().ToString("o")
        git_sha       = $gitSha
        os            = "$($os.Caption) ($($os.Version))"
        cpu_model     = $cpu.Name
        cpu_cores     = $cpu.NumberOfCores
        cpu_threads   = $cpu.NumberOfLogicalProcessors
        total_ram_gb  = [math]::Round($os.TotalVisibleMemorySize / 1MB, 2)
        docker_server = $dockerVer
        steady_runs   = $SteadyRuns
        w1_rate       = $W1Rate
        w5_messages   = $W5Messages
    }
    $envInfo | ConvertTo-Json -Depth 4 | Set-Content (Join-Path $ResultsRoot "environment.json") -Encoding UTF8
}

function Start-StatsSampler([string]$ContainerName, [string]$OutCsv) {
    "timestamp_ms,cpu_pct,mem_mib,mem_limit_mib,mem_pct" | Set-Content $OutCsv -Encoding UTF8
    return Start-Job -ScriptBlock {
        param($c, $out)
        while ($true) {
            $ts = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
            $line = docker stats --no-stream --format "{{.CPUPerc}},{{.MemUsage}},{{.MemPerc}}" $c 2>$null
            if ($line) {
                $parts = $line -split ","
                $cpu = ($parts[0] -replace "%","").Trim()
                $memParts = ($parts[1] -split "/")
                $usedRaw = $memParts[0].Trim()
                $limRaw  = $memParts[1].Trim()
                $toMiB = {
                    param($v)
                    if ($v -match "([\d\.]+)GiB") { return [math]::Round([double]$matches[1] * 1024, 2) }
                    if ($v -match "([\d\.]+)MiB") { return [math]::Round([double]$matches[1], 2) }
                    if ($v -match "([\d\.]+)KiB") { return [math]::Round([double]$matches[1] / 1024, 4) }
                    return 0
                }
                $used = & $toMiB $usedRaw
                $lim  = & $toMiB $limRaw
                $mpct = ($parts[2] -replace "%","").Trim()
                "$ts,$cpu,$used,$lim,$mpct" | Add-Content $out -Encoding UTF8
            }
            Start-Sleep -Seconds 1
        }
    } -ArgumentList $ContainerName, $OutCsv
}

function Stop-StatsSampler($Job) {
    if ($Job) {
        Stop-Job $Job -ErrorAction SilentlyContinue
        Remove-Job $Job -Force -ErrorAction SilentlyContinue
    }
}

function Reset-DatabaseAndRedis {
    docker exec frb-postgres psql -U fintech -d fintech -c "TRUNCATE TABLE outbox_events, ledger_entries, transfers RESTART IDENTITY CASCADE; DELETE FROM accounts WHERE account_type = 'CUSTOMER';" | Out-Null
    docker exec frb-redis redis-cli FLUSHALL | Out-Null
}

function Wait-Healthy([int]$TimeoutSec = 60) {
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    while ($sw.Elapsed.TotalSeconds -lt $TimeoutSec) {
        try {
            $resp = Invoke-WebRequest -Uri "http://127.0.0.1:8080/health" -UseBasicParsing -TimeoutSec 2
            if ($resp.StatusCode -eq 200) {
                $sw.Stop()
                return [math]::Round($sw.Elapsed.TotalMilliseconds, 1)
            }
        } catch {}
        Start-Sleep -Milliseconds 100
    }
    return -1
}

Write-Host "=== Capturing Environment & Building Helper Tools ==="
Capture-Environment
docker build -t frb-bench-tools (Join-Path $RepoRoot "benchmarks") -f (Join-Path $RepoRoot "benchmarks\Dockerfile.tools")

Write-Host "=== Booting Shared Infra ==="
docker compose -f "$RepoRoot\infra\docker-compose.yml" up -d postgres redis redpanda redpanda-init sanctions-init prometheus grafana

$MetaSummary = @{}

foreach ($stack in $Stacks) {
    $profile = $ProfileMap[$stack]
    $container = "frb-$stack"
    Write-Host "`n============================================================"
    Write-Host "BUILDING & MEASURING IMAGE: $stack"
    Write-Host "============================================================"

    $buildSw = [System.Diagnostics.Stopwatch]::StartNew()
    docker compose -f "$RepoRoot\infra\docker-compose.yml" -f "$RepoRoot\infra\docker-compose.services.yml" --profile $profile build $stack
    $buildSw.Stop()

    $imgName = "fintech-runtime-bench-$stack"
    $imgBytes = [long](docker image inspect $imgName --format "{{.Size}}" 2>$null)
    $loc = (Get-ChildItem -Recurse -File (Join-Path $RepoRoot "services\$stack") -Include *.java,*.go,*.rs | Get-Content | Measure-Object -Line).Lines

    # 256MB Survival Check
    Write-Host "--> 256MB Survival Check for $stack..."
    $env:SERVICE_CPUS = "1.0"; $env:SERVICE_MEM = "256m"; $env:APP_MODE = "api"; $env:RISK_VELOCITY_LIMIT = "1000000"
    Reset-DatabaseAndRedis
    docker compose -f "$RepoRoot\infra\docker-compose.yml" -f "$RepoRoot\infra\docker-compose.services.yml" --profile $profile up -d --force-recreate $stack
    $surviveMs = Wait-Healthy 45
    $survived256 = ($surviveMs -gt 0)
    docker compose -f "$RepoRoot\infra\docker-compose.yml" -f "$RepoRoot\infra\docker-compose.services.yml" --profile $profile stop $stack | Out-Null

    $MetaSummary[$stack] = @{
        build_seconds    = [math]::Round($buildSw.Elapsed.TotalSeconds, 2)
        image_size_mb    = [math]::Round($imgBytes / 1MB, 2)
        source_loc       = $loc
        survived_256mb   = $survived256
        startup_256mb_ms = $surviveMs
    }

    foreach ($budgetName in $Profiles) {
        $budget = $BudgetMap[$budgetName]
        $outDir = Join-Path $ResultsRoot "$budgetName\$stack"
        New-Item -ItemType Directory -Force -Path $outDir | Out-Null
        $env:SERVICE_CPUS = $budget.cpus
        $env:SERVICE_MEM  = $budget.mem
        $env:APP_MODE     = "api"
        $env:RISK_VELOCITY_LIMIT = "1000000"

        Write-Host "`n--- [$budgetName] $stack: Cold Start (3x) ---"
        $coldStarts = @()
        for ($i = 1; $i -le 3; $i++) {
            docker compose -f "$RepoRoot\infra\docker-compose.yml" -f "$RepoRoot\infra\docker-compose.services.yml" --profile $profile rm -sf $stack | Out-Null
            $sw = [System.Diagnostics.Stopwatch]::StartNew()
            docker compose -f "$RepoRoot\infra\docker-compose.yml" -f "$RepoRoot\infra\docker-compose.services.yml" --profile $profile up -d --no-deps $stack | Out-Null
            $ms = Wait-Healthy 60
            $sw.Stop()
            $coldStarts += [math]::Round($sw.Elapsed.TotalMilliseconds, 1)
        }
        @{ runs_ms = $coldStarts; median_ms = ($coldStarts | Sort-Object)[1] } | ConvertTo-Json | Set-Content (Join-Path $outDir "cold_start.json") -Encoding UTF8

        # W2: Immediate Payday Spike on fresh container
        Write-Host "--- [$budgetName] $stack: W2 Payday Spike (60s warmup curve) ---"
        Reset-DatabaseAndRedis
        docker compose -f "$RepoRoot\infra\docker-compose.yml" -f "$RepoRoot\infra\docker-compose.services.yml" --profile $profile up -d --force-recreate --no-deps $stack | Out-Null
        Wait-Healthy 60 | Out-Null
        $sampler = Start-StatsSampler $container (Join-Path $outDir "w2_stats.csv")
        docker run --rm --network frb-net -v "${RepoRoot}\benchmarks\k6:/scripts:ro" -v "${outDir}:/results" `
            -e SERVICE_URL=http://payment-service:8080 -e BURST_RATE=120 -e SUMMARY_OUT=/results/w2_summary.json `
            grafana/k6:0.55.0 run /scripts/w2_cold_start_spike.js
        Stop-StatsSampler $sampler

        # W1: Steady Mixed Payment Traffic (3 repeated runs)
        for ($run = 1; $run -le $SteadyRuns; $run++) {
            Write-Host "--- [$budgetName] $stack: W1 Steady Mixed Traffic (run $run/$SteadyRuns) ---"
            Reset-DatabaseAndRedis
            $sampler = Start-StatsSampler $container (Join-Path $outDir "w1_run${run}_stats.csv")
            docker run --rm --network frb-net -v "${RepoRoot}\benchmarks\k6:/scripts:ro" -v "${outDir}:/results" `
                -e SERVICE_URL=http://payment-service:8080 -e TARGET_RATE=$W1Rate -e SUMMARY_OUT="/results/w1_run${run}_summary.json" `
                grafana/k6:0.55.0 run /scripts/w1_steady_payments.js
            Stop-StatsSampler $sampler
            Invoke-WebRequest -Uri "http://127.0.0.1:8080/metrics" -UseBasicParsing | Select-Object -ExpandProperty Content | Set-Content (Join-Path $outDir "w1_run${run}_metrics.prom") -Encoding UTF8
        }

        # W3: Hot-Account Contention & Idempotency Storm
        Write-Host "--- [$budgetName] $stack: W3 Hot-Account Contention ---"
        Reset-DatabaseAndRedis
        $sampler = Start-StatsSampler $container (Join-Path $outDir "w3_stats.csv")
        docker run --rm --network frb-net -v "${RepoRoot}\benchmarks\k6:/scripts:ro" -v "${outDir}:/results" `
            -e SERVICE_URL=http://payment-service:8080 -e TARGET_RATE=100 -e SUMMARY_OUT=/results/w3_summary.json `
            grafana/k6:0.55.0 run /scripts/w3_hot_account_contention.js
        Stop-StatsSampler $sampler

        # W4: End-of-Day Reconciliation over 100k Ledger Entries
        Write-Host "--- [$budgetName] $stack: W4 EOD Reconciliation (100k rows) ---"
        Reset-DatabaseAndRedis
        docker run --rm --network frb-net frb-bench-tools seed_ledger.py --dsn postgresql://fintech:fintech@postgres:5432/fintech --transfers 33500
        $sampler = Start-StatsSampler $container (Join-Path $outDir "w4_stats.csv")
        docker run --rm --network frb-net -v "${RepoRoot}\benchmarks\k6:/scripts:ro" -v "${outDir}:/results" `
            -e SERVICE_URL=http://payment-service:8080 -e MAX_ENTRIES=100000 -e ITERATIONS=8 -e SUMMARY_OUT=/results/w4_summary.json `
            grafana/k6:0.55.0 run /scripts/w4_eod_reconciliation.js
        Stop-StatsSampler $sampler
        Invoke-WebRequest -Uri "http://127.0.0.1:8080/metrics" -UseBasicParsing | Select-Object -ExpandProperty Content | Set-Content (Join-Path $outDir "w4_metrics.prom") -Encoding UTF8

        # W5: Async Redpanda Clearing Drain (200k messages)
        Write-Host "--- [$budgetName] $stack: W5 Redpanda Async Drain ($W5Messages msgs) ---"
        docker compose -f "$RepoRoot\infra\docker-compose.yml" -f "$RepoRoot\infra\docker-compose.services.yml" --profile $profile rm -sf $stack | Out-Null
        docker exec frb-redpanda rpk topic delete payments.clearing.in --brokers redpanda:9092 2>$null | Out-Null
        docker exec frb-redpanda rpk topic create payments.clearing.in --brokers redpanda:9092 --partitions 6 --replicas 1 | Out-Null
        docker run --rm --network frb-net frb-bench-tools w5_kafka_drain.py --seed --brokers redpanda:9092 --count $W5Messages

        $env:APP_MODE = "consumer"
        $env:KAFKA_GROUP_ID = "clearing-$stack-$budgetName-$(Get-Random)"
        docker compose -f "$RepoRoot\infra\docker-compose.yml" -f "$RepoRoot\infra\docker-compose.services.yml" --profile $profile up -d --force-recreate --no-deps $stack | Out-Null
        $sampler = Start-StatsSampler $container (Join-Path $outDir "w5_stats.csv")
        docker run --rm --network frb-net -v "${outDir}:/results" frb-bench-tools w5_kafka_drain.py `
            --monitor --service-url http://payment-service:8080 --count $W5Messages --output /results/w5_drain.json
        Stop-StatsSampler $sampler

        docker compose -f "$RepoRoot\infra\docker-compose.yml" -f "$RepoRoot\infra\docker-compose.services.yml" --profile $profile rm -sf $stack | Out-Null
    }
}

$MetaSummary | ConvertTo-Json -Depth 5 | Set-Content (Join-Path $ResultsRoot "build_and_survival.json") -Encoding UTF8
Write-Host "`n=== All benchmarks completed! Raw results written to $ResultsRoot ==="
