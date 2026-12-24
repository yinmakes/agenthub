# syntax=docker/dockerfile:1

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml ./
COPY agenthub-runtime/pom.xml agenthub-runtime/
COPY agenthub-web/pom.xml agenthub-web/
COPY agenthub-server/pom.xml agenthub-server/
COPY agenthub-runtime/src agenthub-runtime/src
COPY agenthub-web/src agenthub-web/src
COPY agenthub-server/src agenthub-server/src
COPY deploy/db/migration deploy/db/migration
RUN mvn -B -ntp -DskipTests package

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S agenthub && adduser -S agenthub -G agenthub \
    && mkdir -p /app/data/workspaces \
    && chown -R agenthub:agenthub /app
COPY --from=build --chown=agenthub:agenthub /src/agenthub-server/target/agenthub-server-0.1.0-SNAPSHOT.jar /app/agenthub.jar

USER agenthub
EXPOSE 18180

ENV SERVER_ADDRESS=0.0.0.0 \
    AGENTHUB_PORT=18180 \
    AGENTHUB_WORKSPACE=/app/data/workspaces

HEALTHCHECK --interval=30s --timeout=5s --start-period=25s --retries=3 \
    CMD wget -q -O /dev/null http://127.0.0.1:18180/api/health || exit 1

ENTRYPOINT ["java", "-jar", "/app/agenthub.jar"]
