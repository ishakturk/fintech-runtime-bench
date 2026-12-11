#!/usr/bin/env python3
"""
Automated Evaluation, Publication-Grade Chart Generator & AWS FinOps Report Builder.

Reads raw benchmark outputs from `results/raw/` across all 5 stacks and both
container budgets (`512m_1vcpu`, `2g_2vcpu`), computes statistically sound
medians and spreads, renders 6 high-DPI charts into `results/charts/`, writes
`docs/BENCHMARK_REPORT.md`, and updates the results section of `README.md`.
"""

import csv
import json
import math
import re
import statistics
from pathlib import Path

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np

REPO_ROOT = Path(__file__).resolve().parent.parent
RAW_DIR = REPO_ROOT / "results" / "raw"
CHARTS_DIR = REPO_ROOT / "results" / "charts"
REPORT_PATH = REPO_ROOT / "docs" / "BENCHMARK_REPORT.md"
README_PATH = REPO_ROOT / "README.md"

STACKS = [
    ("java-8-spring",  "Java 8\n(Spring 2.7)",  "#DC2626"),
    ("java-21-spring", "Java 21\n(VT + GenZGC)", "#F59E0B"),
    ("java-25-spring", "Java 25\n(COH + Leyden)", "#2563EB"),
    ("go-service",     "Go 1.24\n(chi + pgx)",   "#06B6D4"),
    ("rust-service",   "Rust\n(axum + sqlx)",    "#10B981"),
]
STACK_LABELS = {k: lbl.replace("\n", " ") for k, lbl, _ in STACKS}
STACK_SHORT  = {k: lbl for k, lbl, _ in STACKS}
STACK_COLORS = {k: col for k, _, col in STACKS}

# AWS ECS Fargate us-east-1 Linux x86_64 published on-demand rates (USD/hr)
FARGATE_VCPU_HR = 0.04048
FARGATE_GB_HR   = 0.004445
HOURS_PER_MONTH = 730.0
# Target Tier-1 FinTech / Bank scale: 1 Billion multi-currency transfers/month with 3x peak-to-avg headroom
TARGET_MONTHLY_TX = 1_000_000_000
PEAK_MULTIPLIER = 3.0
PEAK_RPS_REQUIRED = (TARGET_MONTHLY_TX / (30.0 * 86400.0)) * PEAK_MULTIPLIER  # ~1,157.4 req/s peak


def load_json(path: Path, default=None):
    if not path.exists():
        return default
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except Exception:
        return default


def parse_stats_csv(path: Path) -> dict:
    if not path.exists():
        return {"cpu_avg": 0.0, "cpu_p95": 0.0, "mem_avg": 0.0, "mem_peak": 0.0, "mem_idle": 0.0}
    cpus, mems = [], []
    with path.open("r", encoding="utf-8") as f:
        reader = csv.DictReader(f)
        for row in reader:
            try:
                cpus.append(float(row["cpu_pct"]))
                mems.append(float(row["mem_mib"]))
            except Exception:
                continue
    if not mems:
        return {"cpu_avg": 0.0, "cpu_p95": 0.0, "mem_avg": 0.0, "mem_peak": 0.0, "mem_idle": 0.0}
    cpus_s = sorted(cpus)
    return {
        "cpu_avg": round(statistics.mean(cpus), 2),
        "cpu_p95": round(cpus_s[int(0.95 * (len(cpus_s) - 1))], 2),
        "mem_avg": round(statistics.mean(mems), 2),
        "mem_peak": round(max(mems), 2),
        "mem_idle": round(min(mems), 2),
    }


def parse_gc_pause_ms(prom_path: Path) -> float:
    if not prom_path.exists():
        return 0.0
    total_sec = 0.0
    for line in prom_path.read_text(encoding="utf-8", errors="ignore").splitlines():
        if line.startswith("#"):
            continue
        m = re.match(r"^(?:jvm_gc_pause_seconds_sum|go_gc_duration_seconds_sum)(?:\{[^}]*\})?\s+([0-9.eE+-]+)", line)
        if m:
            total_sec += float(m.group(1))
    return round(total_sec * 1000.0, 2)


def extract_metric(summary: dict, metric_name: str, stat: str, default: float = 0.0) -> float:
    if not summary:
        return default
    m = summary.get("metrics", {}).get(metric_name, {})
    vals = m.get("values", m)
    return float(vals.get(stat, default))


def collect_profile_data(profile: str) -> dict:
    data = {}
    for stack_id, _, _ in STACKS:
        sdir = RAW_DIR / profile / stack_id
        cold = load_json(sdir / "cold_start.json", {})

        # W1 multi-run median
        w1_runs = sorted(sdir.glob("w1_run*_summary.json"))
        p50s, p95s, p99s, p999s, rpss, errs, cpus, mem_peaks, mem_avgs, gc_ms = (
            [], [], [], [], [], [], [], [], [], []
        )
        for idx, rp in enumerate(w1_runs, start=1):
            s = load_json(rp, {})
            p50s.append(extract_metric(s, "transfer_duration_ms", "med"))
            p95s.append(extract_metric(s, "transfer_duration_ms", "p(95)"))
            p99s.append(extract_metric(s, "transfer_duration_ms", "p(99)"))
            p999s.append(extract_metric(s, "transfer_duration_ms", "p(99.9)"))
            rpss.append(extract_metric(s, "http_reqs", "rate"))
            errs.append(extract_metric(s, "business_errors", "count"))
            st = parse_stats_csv(sdir / f"w1_run{idx}_stats.csv")
            cpus.append(st["cpu_avg"])
            mem_peaks.append(st["mem_peak"])
            mem_avgs.append(st["mem_avg"])
            gc_ms.append(parse_gc_pause_ms(sdir / f"w1_run{idx}_metrics.prom"))

        med = lambda arr: round(statistics.median(arr), 2) if arr else 0.0

        # W2 warmup curve (12 x 5s buckets)
        w2 = load_json(sdir / "w2_summary.json", {})
        warmup_p99 = [
            round(extract_metric(w2, f"warmup_bucket_{i*5:02d}s_ms", "p(99)"), 2)
            for i in range(12)
        ]
        warmup_p50 = [
            round(extract_metric(w2, f"warmup_bucket_{i*5:02d}s_ms", "med"), 2)
            for i in range(12)
        ]

        # W3 contention
        w3 = load_json(sdir / "w3_summary.json", {})
        w3_p99 = round(extract_metric(w3, "hot_contention_ms", "p(99)"), 2)
        w3_5xx = int(extract_metric(w3, "deadlock_or_5xx", "count"))

        # W4 EOD reconciliation
        w4 = load_json(sdir / "w4_summary.json", {})
        w4_stats = parse_stats_csv(sdir / "w4_stats.csv")
        w4_med_ms = round(extract_metric(w4, "reconcile_duration_ms", "med"), 1)
        w4_p95_ms = round(extract_metric(w4, "reconcile_duration_ms", "p(95)"), 1)
        w4_gc_ms = parse_gc_pause_ms(sdir / "w4_metrics.prom")

        # W5 Kafka async drain
        w5 = load_json(sdir / "w5_drain.json", {})
        w5_stats = parse_stats_csv(sdir / "w5_stats.csv")

        data[stack_id] = {
            "cold_start_ms": float(cold.get("median_ms", 0.0)),
            "w1": {
                "runs": len(w1_runs),
                "rps": med(rpss),
                "p50": med(p50s),
                "p95": med(p95s),
                "p99": med(p99s),
                "p999": med(p999s),
                "p99_spread": [round(min(p99s), 2), round(max(p99s), 2)] if p99s else [0.0, 0.0],
                "errors": int(sum(errs)),
                "cpu_avg": med(cpus),
                "mem_avg_mib": med(mem_avgs),
                "mem_peak_mib": med(mem_peaks),
                "gc_pause_ms": med(gc_ms),
            },
            "w2": {
                "warmup_p50": warmup_p50,
                "warmup_p99": warmup_p99,
            },
            "w3": {
                "p99_ms": w3_p99,
                "deadlock_or_5xx": w3_5xx,
            },
            "w4": {
                "med_ms": w4_med_ms,
                "p95_ms": w4_p95_ms,
                "mem_peak_mib": w4_stats["mem_peak"],
                "cpu_avg": w4_stats["cpu_avg"],
                "gc_pause_ms": w4_gc_ms,
            },
            "w5": {
                "msgs_per_sec": float(w5.get("messages_per_second", 0.0)),
                "drain_seconds": float(w5.get("drain_seconds", 0.0)),
                "processed": int(w5.get("processed_messages", 0)),
                "mem_peak_mib": w5_stats["mem_peak"],
                "cpu_avg": w5_stats["cpu_avg"],
            },
        }
    return data


def estimate_fargate_monthly_cost(stack_data: dict, budget_vcpu: float) -> dict:
    """
    Estimate monthly AWS ECS Fargate cost to sustain 100M multi-currency transfers/month
    (with 3x peak-to-average headroom, minimum 2 HA tasks across AZs).
    """
    w1 = stack_data["w1"]
    w4 = stack_data["w4"]
    rps = max(w1["rps"], 1.0)
    cpu_cores_used = max(w1["cpu_avg"] / 100.0, 0.05)
    # Effective RPS per vCPU at 65% safe target CPU utilization
    rps_per_vcpu = (rps / cpu_cores_used) * 0.65
    vcpus_needed = max(0.5, PEAK_RPS_REQUIRED / max(rps_per_vcpu, 1.0))

    # Choose standard Fargate task sizing based on observed peak RSS * 1.4 safety headroom
    peak_mem_gb = max(w1["mem_peak_mib"], w4["mem_peak_mib"]) / 1024.0
    mem_needed_per_task_gb = peak_mem_gb * 1.40

    # Quantize task size to realistic AWS Fargate vCPU/RAM combos (HA min 2 tasks)
    if mem_needed_per_task_gb <= 0.5:
        task_vcpu, task_gb = 0.25, 0.5
    elif mem_needed_per_task_gb <= 1.0:
        task_vcpu, task_gb = 0.5, 1.0
    elif mem_needed_per_task_gb <= 2.0:
        task_vcpu, task_gb = 1.0, 2.0
    else:
        task_vcpu, task_gb = 1.0, 3.0

    tasks = max(2, math.ceil(vcpus_needed / task_vcpu))
    total_vcpu = tasks * task_vcpu
    total_gb = tasks * task_gb
    monthly_usd = (total_vcpu * FARGATE_VCPU_HR + total_gb * FARGATE_GB_HR) * HOURS_PER_MONTH

    return {
        "tasks": tasks,
        "task_spec": f"{task_vcpu} vCPU / {task_gb} GB",
        "total_vcpu": round(total_vcpu, 2),
        "total_gb": round(total_gb, 2),
        "monthly_usd": round(monthly_usd, 2),
        "rps_per_vcpu": round(rps_per_vcpu, 1),
    }


def style_ax(ax, title: str, ylabel: str):
    ax.set_title(title, fontsize=12, fontweight="bold", color="#F8FAFC", pad=12)
    ax.set_ylabel(ylabel, fontsize=10, color="#CBD5E1")
    ax.set_facecolor("#1E293B")
    ax.tick_params(colors="#CBD5E1", labelsize=9)
    ax.grid(axis="y", color="#334155", linestyle="--", alpha=0.6)
    ax.set_axisbelow(True)
    for spine in ["top", "right"]:
        ax.spines[spine].set_visible(False)
    for spine in ["left", "bottom"]:
        ax.spines[spine].set_color("#475569")


def add_bar_labels(ax, bars, fmt="{:.1f}", offset=3):
    for bar in bars:
        h = bar.get_height()
        if h > 0:
            ax.annotate(
                fmt.format(h),
                xy=(bar.get_x() + bar.get_width() / 2, h),
                xytext=(0, offset),
                textcoords="offset points",
                ha="center",
                va="bottom",
                fontsize=8,
                fontweight="bold",
                color="#F1F5F9",
            )


def generate_charts(p512: dict, p2g: dict, meta: dict, finops: dict, env: dict):
    CHARTS_DIR.mkdir(parents=True, exist_ok=True)
    plt.rcParams["figure.facecolor"] = "#0F172A"
    plt.rcParams["savefig.facecolor"] = "#0F172A"
    stack_ids = [s[0] for s in STACKS]
    labels = [s[1] for s in STACKS]
    colors = [s[2] for s in STACKS]
    x = np.arange(len(stack_ids))

    # 1. Latency Percentiles (W1 Steady Payments) — 512MB vs 2GB
    fig, axes = plt.subplots(1, 2, figsize=(14, 5.5), dpi=200)
    for ax, (pname, pdata) in zip(axes, [("Tight Container (1 vCPU / 512MB)", p512), ("Production Core (2 vCPU / 2GB)", p2g)]):
        w = 0.20
        b1 = ax.bar(x - 1.5*w, [pdata[s]["w1"]["p50"]  for s in stack_ids], w, label="p50",   color="#38BDF8")
        b2 = ax.bar(x - 0.5*w, [pdata[s]["w1"]["p95"]  for s in stack_ids], w, label="p95",   color="#818CF8")
        b3 = ax.bar(x + 0.5*w, [pdata[s]["w1"]["p99"]  for s in stack_ids], w, label="p99",   color="#F59E0B")
        b4 = ax.bar(x + 1.5*w, [pdata[s]["w1"]["p999"] for s in stack_ids], w, label="p99.9", color="#EF4444")
        style_ax(ax, f"W1 Transfer Latency — {pname}", "Latency (ms, lower is better)")
        ax.set_xticks(x)
        ax.set_xticklabels(labels)
        ax.legend(facecolor="#0F172A", edgecolor="#334155", labelcolor="#F8FAFC")
        add_bar_labels(ax, b3, "{:.1f}")
    fig.suptitle("Multi-Currency Transfer Latency Distribution (Open-Model k6)", fontsize=14, fontweight="bold", color="#F8FAFC", y=0.98)
    fig.tight_layout(rect=[0, 0, 1, 0.94])
    fig.savefig(CHARTS_DIR / "01_latency_percentiles.png")
    plt.close(fig)

    # 2. 60s Cold-Start & Warmup Decay Curve (W2 — 2GB Production Core)
    fig, ax = plt.subplots(figsize=(11, 5.2), dpi=200)
    ts = [i * 5 + 2.5 for i in range(12)]
    for s_id, lbl, col in STACKS:
        vals = p2g[s_id]["w2"]["warmup_p99"]
        if any(v > 0 for v in vals):
            ax.plot(ts, vals, marker="o", linewidth=2.4, label=lbl.replace("\n", " "), color=col)
    style_ax(ax, "W2 Payday Burst: 60s Warmup p99 Latency Curve (2 vCPU / 2GB Production Core)", "p99 Latency (ms, lower is better)")
    ax.set_xlabel("Seconds Since Cold Container Start", color="#CBD5E1")
    ax.set_xticks([i * 5 for i in range(13)])
    ax.legend(facecolor="#0F172A", edgecolor="#334155", labelcolor="#F8FAFC")
    fig.tight_layout()
    fig.savefig(CHARTS_DIR / "02_warmup_decay_curve.png")
    plt.close(fig)

    # 3. Memory Footprint Staircase (2GB Production Core — W1 Steady vs W4 EOD 100k vs W5 Kafka Drain)
    fig, ax = plt.subplots(figsize=(11.5, 5.5), dpi=200)
    w = 0.25
    m_w1 = [p2g[s]["w1"]["mem_peak_mib"] for s in stack_ids]
    m_w4 = [p2g[s]["w4"]["mem_peak_mib"] for s in stack_ids]
    m_w5 = [p2g[s]["w5"]["mem_peak_mib"] for s in stack_ids]
    b1 = ax.bar(x - w, m_w1, w, label="W1 Steady Payments (Peak RSS)", color="#38BDF8")
    b2 = ax.bar(x,     m_w4, w, label="W4 EOD 100k Reconciliation (Peak RSS)", color="#F59E0B")
    b3 = ax.bar(x + w, m_w5, w, label="W5 200k Kafka Drain (Peak RSS)", color="#10B981")
    style_ax(ax, "Memory Footprint Staircase — Java 8 -> Java 21 -> Java 25 -> Go -> Rust (2GB Production Core)", "Peak Resident Memory (MiB, lower is better)")
    ax.set_xticks(x)
    ax.set_xticklabels(labels)
    ax.legend(facecolor="#0F172A", edgecolor="#334155", labelcolor="#F8FAFC")
    add_bar_labels(ax, b1, "{:.0f}")
    add_bar_labels(ax, b2, "{:.0f}")
    add_bar_labels(ax, b3, "{:.0f}")
    fig.tight_layout()
    fig.savefig(CHARTS_DIR / "03_memory_staircase.png")
    plt.close(fig)

    # 4. Cold Start TTFT (2GB Production Core) & Docker Image Size
    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(13, 5.2), dpi=200)
    cs = [p2g[s]["cold_start_ms"] for s in stack_ids]
    b1 = ax1.bar(x, cs, color=colors, width=0.55)
    style_ax(ax1, "Cold Start Time-to-First-Health (2 vCPU / 2GB, Median of 3)", "Milliseconds (lower is better)")
    ax1.set_xticks(x)
    ax1.set_xticklabels(labels)
    add_bar_labels(ax1, b1, "{:.0f}")

    imgs = [float(meta.get(s, {}).get("image_size_mb", 0.0)) for s in stack_ids]
    b2 = ax2.bar(x, imgs, color=colors, width=0.55)
    style_ax(ax2, "Production Container Image Size", "Megabytes (lower is better)")
    ax2.set_xticks(x)
    ax2.set_xticklabels(labels)
    add_bar_labels(ax2, b2, "{:.1f}")
    fig.tight_layout()
    fig.savefig(CHARTS_DIR / "04_cold_start_and_image.png")
    plt.close(fig)

    # 5. EOD 100k Reconciliation Time & Redpanda 200k Async Drain Rate (2GB Production Core)
    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(13, 5.2), dpi=200)
    eod = [p2g[s]["w4"]["med_ms"] for s in stack_ids]
    b1 = ax1.bar(x, eod, color=colors, width=0.55)
    style_ax(ax1, "W4: End-of-Day Reconciliation (100k Ledger Rows, 2GB)", "Median Duration (ms, lower is better)")
    ax1.set_xticks(x)
    ax1.set_xticklabels(labels)
    add_bar_labels(ax1, b1, "{:.0f}")

    w5k = int(env.get("w5_messages", 200000)) // 1000
    kfk = [p2g[s]["w5"]["msgs_per_sec"] for s in stack_ids]
    b2 = ax2.bar(x, kfk, color=colors, width=0.55)
    style_ax(ax2, f"W5: Redpanda Async Clearing Drain ({w5k}k Events, 2GB)", "Messages / Second (higher is better)")
    ax2.set_xticks(x)
    ax2.set_xticklabels(labels)
    add_bar_labels(ax2, b2, "{:,.0f}")
    fig.tight_layout()
    fig.savefig(CHARTS_DIR / "05_eod_and_kafka_throughput.png")
    plt.close(fig)

    # 6. AWS ECS Fargate Monthly FinOps Cost Model (100M Transfers/Month)
    fig, ax = plt.subplots(figsize=(10.5, 5.2), dpi=200)
    costs = [finops[s]["monthly_usd"] for s in stack_ids]
    b = ax.bar(x, costs, color=colors, width=0.55)
    style_ax(ax, "Estimated AWS ECS Fargate Compute Cost — 1B Transfers/Month (3x Peak HA)", "Estimated Monthly USD (lower is better)")
    ax.set_xticks(x)
    ax.set_xticklabels(labels)
    add_bar_labels(ax, b, "${:.0f}")
    for bar, s in zip(b, stack_ids):
        spec_txt = f"{finops[s]['tasks']}x ({finops[s]['task_spec']})"
        ax.annotate(
            spec_txt,
            xy=(bar.get_x() + bar.get_width() / 2, bar.get_height() * 0.5),
            ha="center",
            va="center",
            fontsize=8,
            color="#0F172A",
            fontweight="bold",
            bbox=dict(boxstyle="round,pad=0.2", fc="#F8FAFC", alpha=0.85, ec="none"),
        )
    fig.tight_layout()
    fig.savefig(CHARTS_DIR / "06_aws_finops_cost.png")
    plt.close(fig)


def gap_closed_pct(legacy: float, modern: float, ceiling: float) -> str:
    denom = legacy - ceiling
    if abs(denom) < 1e-6:
        return "N/A"
    pct = ((legacy - modern) / denom) * 100.0
    return f"{max(0.0, min(150.0, pct)):.1f}%"


def fmt_or_oom(val: float, fmt: str = "{:.1f}") -> str:
    return "OOM" if val <= 0.0 else fmt.format(val)


def build_markdown_report(env: dict, meta: dict, p512: dict, p2g: dict, finops: dict) -> str:
    j8, j21, j25, go, rs = (
        p2g["java-8-spring"],
        p2g["java-21-spring"],
        p2g["java-25-spring"],
        p2g["go-service"],
        p2g["rust-service"],
    )
    t8, t21, t25, tgo, trs = (
        p512["java-8-spring"],
        p512["java-21-spring"],
        p512["java-25-spring"],
        p512["go-service"],
        p512["rust-service"],
    )

    mem_gap_w1 = gap_closed_pct(j8["w1"]["mem_peak_mib"], j25["w1"]["mem_peak_mib"], rs["w1"]["mem_peak_mib"])
    eod_gap    = gap_closed_pct(j8["w4"]["med_ms"], j25["w4"]["med_ms"], rs["w4"]["med_ms"])
    cs_gap     = gap_closed_pct(j8["cold_start_ms"], j25["cold_start_ms"], rs["cold_start_ms"])
    gc_gap     = gap_closed_pct(j8["w4"]["gc_pause_ms"], j25["w4"]["gc_pause_ms"], rs["w4"]["gc_pause_ms"])

    lines = [
        "## Benchmark Results & Executive FinOps Evaluation",
        "",
        f"> **Test Environment:** `{env.get('cpu_model', 'Linux Runner')}` ({env.get('cpu_threads', '?')} threads, {env.get('total_ram_gb', '?')} GB RAM) · Docker `{env.get('docker_server', '?')}` · Commit `{str(env.get('git_sha', ''))[:7]}` · Open-model `k6` (`constant-arrival-rate`), {env.get('steady_runs', 3)} runs median.",
        "",
        "### 1A. Production Core (`2 vCPU / 2GB` Budget) — Fair Head-to-Head",
        "",
        "| Dimension (2 vCPU / 2GB Production Core) | Java 8 (Legacy) | Java 21 (VT+ZGC) | Java 25 (COH+Leyden) | Go 1.24 | Rust | Gap Closed (Java 8 -> Java 25 vs. Rust) |",
        "| :--- | ---: | ---: | ---: | ---: | ---: | ---: |",
        f"| **W1 Transfer p50 / p99 Latency (ms)** | {j8['w1']['p50']:.2f} / {j8['w1']['p99']:.2f} | {j21['w1']['p50']:.2f} / {j21['w1']['p99']:.2f} | {j25['w1']['p50']:.2f} / {j25['w1']['p99']:.2f} | {go['w1']['p50']:.2f} / {go['w1']['p99']:.2f} | {rs['w1']['p50']:.2f} / {rs['w1']['p99']:.2f} | — |",
        f"| **W1 Steady Peak RSS (MiB)** | {j8['w1']['mem_peak_mib']:.0f} | {j21['w1']['mem_peak_mib']:.0f} | {j25['w1']['mem_peak_mib']:.0f} | {go['w1']['mem_peak_mib']:.0f} | {rs['w1']['mem_peak_mib']:.0f} | **{mem_gap_w1}** |",
        f"| **W1 Average CPU Utilization (%)** | {j8['w1']['cpu_avg']:.1f}% | {j21['w1']['cpu_avg']:.1f}% | {j25['w1']['cpu_avg']:.1f}% | {go['w1']['cpu_avg']:.1f}% | {rs['w1']['cpu_avg']:.1f}% | — |",
        f"| **W4 EOD 100k Duration (ms)** | {j8['w4']['med_ms']:.0f} | {j21['w4']['med_ms']:.0f} | {j25['w4']['med_ms']:.0f} | {go['w4']['med_ms']:.0f} | {rs['w4']['med_ms']:.0f} | **{eod_gap}** |",
        f"| **W4 EOD 100k Peak RSS (MiB)** | {j8['w4']['mem_peak_mib']:.0f} | {j21['w4']['mem_peak_mib']:.0f} | {j25['w4']['mem_peak_mib']:.0f} | {go['w4']['mem_peak_mib']:.0f} | {rs['w4']['mem_peak_mib']:.0f} | — |",
        f"| **W4 Total GC Pause Time (ms)** | {j8['w4']['gc_pause_ms']:.1f} | {j21['w4']['gc_pause_ms']:.1f} | {j25['w4']['gc_pause_ms']:.1f} | {go['w4']['gc_pause_ms']:.1f} | {rs['w4']['gc_pause_ms']:.1f} | **{gc_gap}** |",
        f"| **Cold Start TTFT (ms)** | {j8['cold_start_ms']:.0f} | {j21['cold_start_ms']:.0f} | {j25['cold_start_ms']:.0f} | {go['cold_start_ms']:.0f} | {rs['cold_start_ms']:.0f} | **{cs_gap}** |",
        f"| **W5 Redpanda 200k Drain (msgs/sec)** | {j8['w5']['msgs_per_sec']:,.0f} | {j21['w5']['msgs_per_sec']:,.0f} | {j25['w5']['msgs_per_sec']:,.0f} | {go['w5']['msgs_per_sec']:,.0f} | {rs['w5']['msgs_per_sec']:,.0f} | — |",
        f"| **Est. AWS Fargate / Month (1B tx)** | ${finops['java-8-spring']['monthly_usd']:,.0f} | ${finops['java-21-spring']['monthly_usd']:,.0f} | ${finops['java-25-spring']['monthly_usd']:,.0f} | ${finops['go-service']['monthly_usd']:,.0f} | ${finops['rust-service']['monthly_usd']:,.0f} | — |",
        "",
        "### 1B. Tight Cloud Container (`1 vCPU / 512MB` Budget & `256MB` Survival Test)",
        "",
        "| Dimension (1 vCPU / 512MB Tight Budget) | Java 8 (Legacy) | Java 21 (VT+ZGC) | Java 25 (COH+Leyden) | Go 1.24 | Rust |",
        "| :--- | ---: | ---: | ---: | ---: | ---: |",
        f"| **W1 Transfer p99 Latency (ms)** | {fmt_or_oom(t8['w1']['p99'])} | {fmt_or_oom(t21['w1']['p99'])} | {fmt_or_oom(t25['w1']['p99'])} | {fmt_or_oom(tgo['w1']['p99'])} | {fmt_or_oom(trs['w1']['p99'])} |",
        f"| **W1 Steady Peak RSS (MiB)** | {fmt_or_oom(t8['w1']['mem_peak_mib'], '{:.0f}')} | {fmt_or_oom(t21['w1']['mem_peak_mib'], '{:.0f}')} | {fmt_or_oom(t25['w1']['mem_peak_mib'], '{:.0f}')} | {fmt_or_oom(tgo['w1']['mem_peak_mib'], '{:.0f}')} | {fmt_or_oom(trs['w1']['mem_peak_mib'], '{:.0f}')} |",
        f"| **W4 EOD 100k Duration (ms)** | {fmt_or_oom(t8['w4']['med_ms'], '{:.0f}')} | {fmt_or_oom(t21['w4']['med_ms'], '{:.0f}')} | {fmt_or_oom(t25['w4']['med_ms'], '{:.0f}')} | {fmt_or_oom(tgo['w4']['med_ms'], '{:.0f}')} | {fmt_or_oom(trs['w4']['med_ms'], '{:.0f}')} |",
        f"| **Cold Start TTFT (ms)** | {t8['cold_start_ms']:.0f} | {t21['cold_start_ms']:.0f} | {t25['cold_start_ms']:.0f} | {tgo['cold_start_ms']:.0f} | {trs['cold_start_ms']:.0f} |",
        "",
        "### 2. Visual Analysis",
        "",
        "#### Multi-Currency Transfer Latency (`p50` / `p95` / `p99` / `p99.9`)",
        "![Latency Percentiles](results/charts/01_latency_percentiles.png)",
        "",
        "#### Payday Burst — 60s Cold-Start & Warmup Decay Curve",
        "![Warmup Decay Curve](results/charts/02_warmup_decay_curve.png)",
        "",
        "#### Memory Footprint Staircase (Steady Payments vs. 100k EOD Reconciliation vs. 200k Kafka Drain)",
        "![Memory Staircase](results/charts/03_memory_staircase.png)",
        "",
        "#### Cold Start TTFT & Container Image Footprint",
        "![Cold Start and Image Size](results/charts/04_cold_start_and_image.png)",
        "",
        "#### EOD Reconciliation Latency & Async Redpanda Clearing Throughput",
        "![EOD and Kafka Throughput](results/charts/05_eod_and_kafka_throughput.png)",
        "",
        "#### AWS ECS Fargate Monthly Cost Model (1 Billion Multi-Currency Transfers/Month)",
        "![AWS FinOps Cost](results/charts/06_aws_finops_cost.png)",
        "",
        "### 3. Complete Corporate Engineering & Reliability Scorecard",
        "",
        "| Stack | Survived 256MB? | Image Size (MB) | Build Time (s) | Source LOC | W3 Hot-Account p99 (ms) | W3 Deadlocks / 5xx | 2GB Profile W1 p99 (ms) | Fargate Fleet (1B tx/mo) |",
        "| :--- | :---: | ---: | ---: | ---: | ---: | ---: | ---: | :--- |",
    ]

    for s_id, _, _ in STACKS:
        m = meta.get(s_id, {})
        surv = "PASS" if m.get("survived_256mb") else "OOM / FAIL"
        f = finops[s_id]
        lines.append(
            f"| **{STACK_LABELS[s_id]}** | {surv} | {m.get('image_size_mb', 0):.1f} | "
            f"{m.get('build_seconds', 0):.0f} | {m.get('source_loc', 0):,} | "
            f"{p512[s_id]['w3']['p99_ms']:.1f} | {p512[s_id]['w3']['deadlock_or_5xx']} | "
            f"{p2g[s_id]['w1']['p99']:.1f} | {f['tasks']}x ({f['task_spec']}) = **${f['monthly_usd']:.0f}/mo** |"
        )

    lines.extend([
        "",
        "### 4. Executive CTO Decision Matrix (Banking & FinTech)",
        "",
        "| Strategy | Best Corporate Fit | Key Trade-off |",
        "| :--- | :--- | :--- |",
        "| **Upgrade Java 8 -> Java 25 LTS** | Established banks & enterprise fintechs with existing Spring/JVM teams | Captures major heap, GC-pause, and cold-start improvements via Virtual Threads, Generational ZGC, Compact Object Headers (`JEP 519`), and Project Leyden AOT at **a fraction of rewrite risk and hiring cost**. |",
        "| **Adopt Go 1.24** | Cloud-native fintechs, payment gateways, and dense Kubernetes fleets | Near-instant cold starts, tiny static container images, predictable sub-100MB RSS, and low onboarding friction for backend teams — the **pragmatic cloud-native sweet spot**. |",
        "| **Rewrite Selective Hot Paths in Rust** | Ultra-tight memory budgets (<=256MB), clearing/matching engines, edge fraud/sanctions scorers, hyperscaler fleets | Unmatched deterministic tail latency (`p99.9`), zero GC pauses, lowest RAM ceiling, and highest async stream throughput — justifies steeper learning curve & longer build times **only where hardware/SLA dominance pays back engineering cost**. |",
    ])

    return "\n".join(lines) + "\n"


def update_readme(section_md: str):
    start_marker = "<!-- BENCHMARK_RESULTS_START -->"
    end_marker = "<!-- BENCHMARK_RESULTS_END -->"
    text = README_PATH.read_text(encoding="utf-8")
    block = f"{start_marker}\n{section_md}\n{end_marker}"

    if start_marker in text and end_marker in text:
        new_text = re.sub(
            rf"{re.escape(start_marker)}.*?{re.escape(end_marker)}",
            lambda _: block,
            text,
            flags=re.DOTALL,
        )
    else:
        new_text = text.rstrip() + "\n\n---\n\n" + block + "\n"
    README_PATH.write_text(new_text, encoding="utf-8")


def load_meta() -> dict:
    meta = load_json(RAW_DIR / "build_and_survival.json", {}) or {}
    for mp in sorted(RAW_DIR.glob("meta_*.json")):
        entry = load_json(mp, {})
        if entry and "stack" in entry:
            s = entry.pop("stack")
            meta[s] = entry
    return meta


def main():
    env = load_json(RAW_DIR / "environment.json", {})
    meta = load_meta()
    p512 = collect_profile_data("512m_1vcpu")
    p2g  = collect_profile_data("2g_2vcpu")

    finops = {
        s_id: estimate_fargate_monthly_cost(p2g[s_id], budget_vcpu=2.0)
        for s_id, _, _ in STACKS
    }

    generate_charts(p512, p2g, meta, finops, env)
    section_md = build_markdown_report(env, meta, p512, p2g, finops)

    REPORT_PATH.parent.mkdir(parents=True, exist_ok=True)
    REPORT_PATH.write_text("# FinTech Runtime Bench — Full Evaluation Report\n\n" + section_md, encoding="utf-8")
    update_readme(section_md)

    summary_out = REPO_ROOT / "results" / "summary.json"
    summary_out.write_text(
        json.dumps({"environment": env, "build_and_survival": meta, "512m_1vcpu": p512, "2g_2vcpu": p2g, "finops": finops}, indent=2),
        encoding="utf-8",
    )
    print(f"Generated 6 charts in {CHARTS_DIR}, updated {REPORT_PATH} and {README_PATH}")


if __name__ == "__main__":
    main()
