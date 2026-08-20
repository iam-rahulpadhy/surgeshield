# Stage 1: Build React + Chart.js dashboard static bundle
FROM node:20-alpine AS frontend-builder
WORKDIR /build/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

# Stage 2: Compile SurgeShield Java 25 core and Demo API JAR
FROM maven:3-eclipse-temurin-25 AS backend-builder
WORKDIR /build
COPY pom.xml ./
COPY src ./src
RUN mvn -B -DskipTests package

# Stage 3: Minimal Java 25 JRE runtime serving Demo API + Dashboard (TCP server stays loopback-isolated)
FROM eclipse-temurin:25-jre
WORKDIR /app

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system surgeshield \
    && useradd --system --gid surgeshield --create-home surgeshield

COPY --from=backend-builder /build/target/surgeshield-0.1.0-SNAPSHOT.jar /app/surgeshield.jar
COPY --from=frontend-builder /build/frontend/dist /app/static
COPY benchmarks/results/benchmark-results.json /app/benchmarks/benchmark-results.json

ENV DEMO_HOST=0.0.0.0 \
    DEMO_PORT=8080 \
    DEMO_MAX_CONCURRENT_RUNS=2 \
    DEMO_RUN_TIMEOUT_SECONDS=15 \
    DEMO_STATIC_DIR=/app/static \
    DEMO_PRERECORDED_PATH=/app/benchmarks/benchmark-results.json \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0"

EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=3s --start-period=10s --retries=3 \
  CMD curl -fsS "http://127.0.0.1:${DEMO_PORT}/api/health" || exit 1

USER surgeshield
STOPSIGNAL SIGTERM

ENTRYPOINT ["java", "-cp", "/app/surgeshield.jar", "com.rahulreigns.surgeshield.demo.DemoMain"]
