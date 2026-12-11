FROM maven:3.9-eclipse-temurin-21 AS builder

WORKDIR /build

COPY pom.xml .
RUN mvn -B -q dependency:go-offline

COPY src ./src
RUN mvn -B -q clean package -DskipTests

FROM eclipse-temurin:21-jre

WORKDIR /app

COPY --from=builder /build/target/payment-ledger.jar /app/app.jar

EXPOSE 8080

ENV JVM_MAX_RAM_PCT="55.0"

ENTRYPOINT ["sh", "-c", "exec java -XX:MaxRAMPercentage=${JVM_MAX_RAM_PCT} -XX:ReservedCodeCacheSize=48m -XX:+UseZGC -XX:+ZGenerational -Djava.security.egd=file:/dev/./urandom -jar /app/app.jar"]
