# FinTech Runtime Bench: Java 8 vs. Java 21 vs. Java 25 vs. Go vs. Rust

[![CI](https://github.com/ishakturk/fintech-runtime-bench/actions/workflows/ci.yml/badge.svg)](https://github.com/ishakturk/fintech-runtime-bench/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

> **The Corporate Engineering Question:**
> In late 2026, headlines about AWS migrating legacy Java services to Rust sparked an intense industry debate. Critics pushed back: *are teams comparing decade-old Java 8 + technical debt against hand-tuned Rust, when upgrading to modern Java 21 / Java 25 LTS might capture most of the gains at a fraction of the risk?*
>
> **`fintech-runtime-bench`** answers this question with controlled, reproducible data on a **real banking & fintech architecture** — not toy `Hello World` endpoints.

---

## Architecture: Payment Core & Double-Entry Ledger

All five stacks implement the **exact same OpenAPI 3.1 contract**, share the **exact same PostgreSQL schema**, **Redis cache**, and **Redpanda (Kafka-compatible) topics**, and pass an identical **Correctness & Concurrency Verification Suite**:

```mermaid
flowchart LR
    Client["k6 Open-Model Load Generator"] --> API["Payment Core Service\n(Java 8 | Java 21 | Java 25 | Go | Rust)"]
    API --> Sanctions["In-Memory Watchlist\n(50k Sanctioned Entities)"]
    API --> Redis["Redis 7\n(Idempotency + Velocity + FX Cache)"]
    API --> PG["PostgreSQL 16\n(Accounts + Double-Entry Ledger + Outbox)"]
    API -- "Outbox Worker" --> RP["Redpanda (Kafka)\npayments.settled / payments.flagged"]
    RP -- "Async Drain Mode" --> API
    API --> Prom["Prometheus + Grafana\n(p99.9 Latency, RSS, CPU, GC Pauses)"]
```

### Real FinTech Features Implemented Across Every Stack
1. **Multi-Currency Double-Entry Ledger (`USD`, `EUR`, `GBP`, `TRY`)** — immutable `DEBIT`, `CREDIT`, and `FEE_REVENUE` postings maintaining strict zero-sum invariants (`SUM(debits) == SUM(credits)` per currency).
2. **Exact Decimal Math & Banker's Rounding (`HALF_EVEN`)** — `BigDecimal` (Java), `shopspring/decimal` (Go), `rust_decimal` (Rust) — zero floating-point drift.
3. **Deadlock-Free ACID Concurrency** — sorted UUID `SELECT ... FOR UPDATE` row locking under opposing high-contention transfers (`A↔B`).
4. **Idempotency & Real-Time Risk/Sanctions Screening** — Redis idempotency keys, sliding-window velocity checks, and inline screening against a 50,000-entry in-memory watchlist.
5. **Transactional Outbox + Kafka/Redpanda Clearing Stream** — atomic outbox writes inside the DB transaction plus a dedicated async consumer drain mode.
6. **End-of-Day (EOD) Reconciliation Engine** — in-memory verification of up to 100k ledger rows to stress-test heap density, object headers, and garbage collection.

---

## The Five Runtimes Under Test

| Stack | Runtime & Frameworks | Corporate Archetype |
| :--- | :--- | :--- |
| **`java-8-spring`** | Eclipse Temurin JDK 8 + Spring Boot 2.7 + Tomcat + G1GC | Legacy enterprise bank baseline |
| **`java-21-spring`** | Eclipse Temurin JDK 21 + Spring Boot 3.4 + Virtual Threads + Generational ZGC | Pragmatic enterprise LTS upgrade |
| **`java-25-spring`** | Eclipse Temurin JDK 25 + Spring Boot 3.5 + Virtual Threads + GenZGC + **Compact Object Headers (`JEP 519`)** + **Project Leyden AOT** | Modern peak JVM counter-argument |
| **`go-service`** | Go 1.24 + `chi` + `pgx/v5` + `shopspring/decimal` + `franz-go` | Cloud-native fintech middle ground |
| **`rust-service`** | Rust (stable, LTO) + `axum` + `tokio` + `sqlx` + `rust_decimal` + `rdkafka` | Zero-GC deterministic ceiling |

---

## Scientific Benchmark Methodology

* **Coordinated Omission Protection:** Open-model `constant-arrival-rate` load profiles in `k6`.
* **Two Container Budgets:** Tight Cloud (`1 vCPU / 512MB RAM` + `256MB` survival check) and Standard Core (`2 vCPU / 2GB RAM`).
* **Five Realistic Workloads:**
  * **W1:** Steady mixed payment traffic (70% multi-currency transfers / 30% statements)
  * **W2:** Cold start (TTFT) & 60s payday burst warmup curve
  * **W3:** Hot-account contention, opposing locks & 15% duplicate idempotency retry storm
  * **W4:** End-of-Day (EOD) Reconciliation batch over 100,000 ledger rows
  * **W5:** Async Redpanda clearing stream drain (200,000 events)
* **Automated FinOps & Gap-Closure Report:** Translates measured CPU/RAM into estimated monthly AWS ECS Fargate costs (100M transfers/month) and calculates the exact percentage of the Java 8 → Rust gap closed by upgrading to Java 25.

---

## Repository Structure

```text
fintech-runtime-bench/
├── spec/                  # OpenAPI 3.1 contract, SQL migrations, business rules, 50k watchlist seed
├── infra/                 # Docker Compose (Postgres, Redis, Redpanda, Prometheus, Grafana)
├── services/
│   ├── java-8-spring/
│   ├── java-21-spring/
│   ├── java-25-spring/
│   ├── go-service/
│   └── rust-service/
├── tests/                 # Shared contract, financial invariant & concurrency verification suite
├── benchmarks/            # k6 workloads (W1-W5) & multi-run orchestration scripts
├── analysis/              # Automated chart generator & AWS FinOps cost model
└── results/               # Reproducible raw datasets & publication-grade charts
```

---

## Status

> **In Progress:** Track progress across Milestones & Issues on [GitHub Issues](https://github.com/ishakturk/fintech-runtime-bench/issues). Benchmark tables, charts, and the Executive CTO Decision Matrix will be populated automatically upon completion of Milestone 4.
