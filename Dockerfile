FROM maven:3-eclipse-temurin-25 AS build
WORKDIR /build
COPY pom.xml ./
COPY src ./src
RUN mvn -B clean package

FROM eclipse-temurin:25-jre
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system surgeshield && useradd --system --gid surgeshield surgeshield
COPY --from=build /build/target/surgeshield-0.1.0-SNAPSHOT.jar /app/surgeshield.jar
ENV DEMO_HOST=0.0.0.0 DEMO_PORT=8080 JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0"
EXPOSE 8080
HEALTHCHECK --interval=15s --timeout=3s --start-period=10s --retries=3 CMD curl -fsS http://127.0.0.1:8080/api/health || exit 1
USER surgeshield
ENTRYPOINT ["java", "-cp", "/app/surgeshield.jar", "com.rahulreigns.surgeshield.Main"]
