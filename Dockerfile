# syntax=docker/dockerfile:1
# Multi-stage ARM64 / multi-arch production image for Waker Java 21 + AgentScope 2.0.5

FROM maven:3.9.9-eclipse-temurin-21-alpine AS builder
WORKDIR /build

COPY pom.xml ./
COPY waker-common/pom.xml waker-common/
COPY waker-storage/pom.xml waker-storage/
COPY waker-knowledge/pom.xml waker-knowledge/
COPY waker-sandbox/pom.xml waker-sandbox/
COPY waker-runtime/pom.xml waker-runtime/
COPY waker-server/pom.xml waker-server/

RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -pl waker-server -am dependency:go-offline

COPY waker-common/src waker-common/src
COPY waker-storage/src waker-storage/src
COPY waker-knowledge/src waker-knowledge/src
COPY waker-sandbox/src waker-sandbox/src
COPY waker-runtime/src waker-runtime/src
COPY waker-server/src waker-server/src

RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -pl waker-server -am -DskipTests package

FROM eclipse-temurin:21.0.6_7-jre-alpine
LABEL org.opencontainers.image.title="waker-java" \
      org.opencontainers.image.version="0.1.0" \
      org.opencontainers.image.description="Waker Java 21 Proactive Digital Employee Platform"

RUN addgroup -S waker && adduser -S -G waker waker \
    && apk add --no-cache curl tzdata gcompat \
    && mkdir -p /app /app/data/workspace /app/data/workspace-data /app/data/state /app/data/skills/shared /app/data/skills/employees \
    && chown -R waker:waker /app

WORKDIR /app

COPY --from=builder --chown=waker:waker /build/waker-server/target/waker-server-*.jar /app/app.jar
COPY --chown=waker:waker skills/builtin /app/skills/builtin

USER waker

ENV TZ=UTC \
    SERVER_PORT=8010 \
    WAKER_WORKSPACE_ROOT=/app/data/workspace \
    WAKER_WORKSPACE_DATA_DIR=/app/data/workspace-data \
    WAKER_STATE_STORE_FILE_ROOT=/app/data/state \
    WAKER_SKILLS_BUILTIN_ROOT=/app/skills/builtin \
    WAKER_SKILLS_SHARED_ROOT=/app/data/skills/shared \
    WAKER_SKILLS_EMPLOYEES_ROOT=/app/data/skills/employees \
    JAVA_OPTS="-XX:MaxRAMPercentage=70.0 -XX:InitialRAMPercentage=25.0 -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/./urandom"

EXPOSE 8010

HEALTHCHECK --interval=15s --timeout=5s --start-period=30s --retries=5 \
    CMD curl -fsS "http://127.0.0.1:${SERVER_PORT}/api/health/ready" >/dev/null || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
