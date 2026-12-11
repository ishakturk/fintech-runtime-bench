# syntax=docker/dockerfile:1

FROM rust:1-bookworm AS builder

RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        cmake \
        pkg-config \
        zlib1g-dev \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

# Cache dependency compilation separately from application source
COPY Cargo.toml ./
RUN mkdir -p src \
    && printf 'fn main() {}\n' > src/main.rs \
    && cargo build --release \
    && rm -rf src

# Build the real application binary (invalidate dummy main.rs fingerprint)
COPY src ./src
RUN rm -rf target/release/rust-service target/release/deps/rust_service* target/release/.fingerprint/rust-service-* \
    && touch src/main.rs \
    && cargo build --release

FROM debian:bookworm-slim AS runtime

RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        ca-certificates \
        zlib1g \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 --create-home appuser

WORKDIR /app
COPY --from=builder /app/target/release/rust-service /usr/local/bin/rust-service

USER appuser

ENV PORT=8080 \
    APP_MODE=api \
    RUNTIME_NAME=rust-service \
    RUST_LOG=info

EXPOSE 8080

ENTRYPOINT ["/usr/local/bin/rust-service"]
