# Contributing & Engineering Standards

This repository follows a **contract-first, issue-driven** workflow to guarantee strict apples-to-apples fairness across all five runtime implementations.

## Branch & PR Workflow
1. Every unit of work maps to a GitHub Issue (`#1`–`#12`).
2. Create a focused feature branch from `main` (e.g., `feat/issue-5-java-8-spring`).
3. Keep commits small, atomic, and prefixed using Conventional Commits (`feat:`, `fix:`, `bench:`, `docs:`, `ci:`).
4. Open a Pull Request linking the issue (`Closes #N`). All PRs must pass GitHub Actions CI before merging.

## Benchmark Fairness Rules
- **Identical Business Logic:** All 5 services must implement the exact rules in [`spec/BUSINESS_RULES.md`](spec/BUSINESS_RULES.md) — exact decimal arithmetic (`HALF_EVEN`), sorted UUID `SELECT ... FOR UPDATE` lock ordering, Redis idempotency & velocity checks, 50,000-entry in-memory sanctions screening, multi-leg double-entry ledger writes, and Transactional Outbox publishing.
- **Identical Resource Pools:** PostgreSQL pool max size = `25`, Redis pool sized consistently, same container CPU & memory cgroups.
- **Zero-Shortcut Gate:** A service is eligible for benchmarking **only** after passing 100% of `tests/verify_service.py` (including opposing-lock concurrency and duplicate idempotency storms).
- **Coordinated Omission Protection:** All load tests use open-model `constant-arrival-rate` executors in `k6`.
