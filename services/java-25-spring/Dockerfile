# syntax=docker/dockerfile:1

FROM maven:3.9-eclipse-temurin-25 AS builder
WORKDIR /build

# Cache Maven dependencies first
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

COPY src ./src
RUN mvn -B -q -DskipTests package

# Extract Spring Boot application layout for Project Leyden AOT Cache training
RUN java -Djarmode=tools -jar target/app.jar extract --destination /build/application

# =============================================================================
# Runtime Stage: Eclipse Temurin 25 JRE + Project Leyden AOT Cache + ZGC + JEP 519
# =============================================================================
FROM eclipse-temurin:25-jre AS runtime
WORKDIR /app

COPY --from=builder /build/application /app/application

# Project Leyden AOT Cache training run (JEP 514/515) with matching JEP 519 + ZGC flags.
# Uses AOT_TRAINING=true and initialization-fail-timeout=-1 so Spring context refreshes cleanly
# without requiring live Postgres/Redis/Redpanda during image build.
RUN java \
    -XX:+UseZGC \
    -XX:+UseCompactObjectHeaders \
    -XX:AOTCacheOutput=/app/app.aot \
    -Dspring.context.exit=onRefresh \
    -Dspring.datasource.hikari.initialization-fail-timeout=-1 \
    -DAOT_TRAINING=true \
    -DOUTBOX_ENABLED=false \
    -jar /app/application/app.jar || true

EXPOSE 8080

ENV JVM_MAX_RAM_PCT="55.0"

ENTRYPOINT ["/bin/sh", "-c", "AOT_OPT=''; if [ -f /app/app.aot ]; then AOT_OPT='-XX:AOTCache=/app/app.aot'; fi; exec java -XX:MaxRAMPercentage=${JVM_MAX_RAM_PCT} -XX:ReservedCodeCacheSize=48m -XX:+UseZGC -XX:+UseCompactObjectHeaders $AOT_OPT -jar /app/application/app.jar"]
