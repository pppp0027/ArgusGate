# syntax=docker/dockerfile:1
# Build from the repository root:
#   docker build -f demo-provider/Dockerfile -t argusgate/demo-provider:0.1.0-SNAPSHOT .
FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /workspace
COPY . .
RUN mvn -q -pl demo-provider -am package -DskipTests

FROM eclipse-temurin:17.0.13_11-jre-jammy
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10002 demo \
    && useradd --uid 10002 --gid 10002 --no-create-home --shell /usr/sbin/nologin demo
WORKDIR /app
COPY --from=build /workspace/demo-provider/target/demo-provider-*.jar /app/app.jar
RUN chown -R demo:demo /app
USER 10002:10002

ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError -Dfile.encoding=UTF-8"
EXPOSE 8082
HEALTHCHECK --interval=10s --timeout=3s --start-period=20s --retries=12 \
    CMD curl -fsS -o /dev/null http://127.0.0.1:8082/echo || exit 1
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
