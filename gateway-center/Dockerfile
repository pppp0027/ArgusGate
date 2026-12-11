# syntax=docker/dockerfile:1
# Build from the repository root:
#   docker build -f gateway-center/Dockerfile -t argusgate/gateway-center:0.1.0-SNAPSHOT .
FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /workspace
COPY . .
RUN mvn -q -pl gateway-center -am package -DskipTests

FROM eclipse-temurin:17.0.13_11-jre-jammy
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10003 argusgate-center \
    && useradd --uid 10003 --gid 10003 --create-home --shell /usr/sbin/nologin argusgate-center
WORKDIR /app
COPY --from=build /workspace/gateway-center/target/gateway-center-*.jar /app/app.jar
RUN chown -R argusgate-center:argusgate-center /app
USER 10003:10003

ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError -Dfile.encoding=UTF-8"
EXPOSE 8081
HEALTHCHECK --interval=10s --timeout=3s --start-period=30s --retries=12 \
    CMD curl -fsS http://127.0.0.1:8081/actuator/health/readiness || exit 1
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
