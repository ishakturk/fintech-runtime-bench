FROM maven:3.9-eclipse-temurin-8 AS builder
WORKDIR /app

COPY pom.xml .
RUN mvn -B -ntp dependency:go-offline

COPY src ./src
RUN mvn -B -ntp package -DskipTests

FROM eclipse-temurin:8-jre
WORKDIR /app

COPY --from=builder /app/target/app.jar /app/app.jar

EXPOSE 8080

ENV JVM_MAX_RAM_PCT="55.0"

ENTRYPOINT ["sh", "-c", "exec java -XX:+UseContainerSupport -XX:MaxRAMPercentage=${JVM_MAX_RAM_PCT} -XX:ReservedCodeCacheSize=48m -XX:+UseG1GC -Djava.security.egd=file:/dev/./urandom -jar /app/app.jar"]
