# syntax=docker/dockerfile:1
# Build from the repository root:
#   docker build -f gateway-core/Dockerfile -t argusgate/gateway-core:0.1.0-SNAPSHOT .
FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /workspace
COPY . .
RUN mvn -q -pl gateway-core -am package -DskipTests

FROM eclipse-temurin:17.0.13_11-jre-jammy
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 argusgate \
    && useradd --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin argusgate
WORKDIR /app
COPY --from=build /workspace/gateway-core/target/gateway-core-*.jar /app/app.jar
RUN chown -R argusgate:argusgate /app
USER 10001:10001

# The management plane must bind 0.0.0.0 inside the container so Prometheus can scrape it;
# Compose publishes the port on the host loopback address only.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError -Dfile.encoding=UTF-8" \
    ARGUSGATE_MANAGEMENT_ADDRESS=0.0.0.0
EXPOSE 8080 18081
HEALTHCHECK --interval=10s --timeout=3s --start-period=20s --retries=12 \
    CMD curl -fsS http://127.0.0.1:18081/actuator/health/readiness || exit 1
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
