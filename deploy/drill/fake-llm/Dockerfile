# syntax=docker/dockerfile:1
# Build from deploy/drill/fake-llm:
#   docker build -t argusgate/fake-llm:0.1.0-SNAPSHOT deploy/drill/fake-llm
FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY FakeLlmServer.java /src/FakeLlmServer.java
RUN javac -d /out /src/FakeLlmServer.java

FROM eclipse-temurin:17.0.13_11-jre-jammy
RUN groupadd --gid 10004 fake-llm \
    && useradd --uid 10004 --gid 10004 --create-home --shell /usr/sbin/nologin fake-llm
WORKDIR /app
COPY --from=build /out /app/classes
USER 10004:10004
ENV FAKE_LLM_PORT=8088 \
    FAKE_LLM_MAX_CONCURRENCY=64
EXPOSE 8088
ENTRYPOINT ["java", "-XX:+ExitOnOutOfMemoryError", "-cp", "/app/classes", "FakeLlmServer"]
