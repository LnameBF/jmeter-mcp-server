# syntax=docker/dockerfile:1

FROM eclipse-temurin:17-jdk-jammy AS builder
WORKDIR /src

COPY gradle ./gradle
COPY gradlew build.gradle.kts settings.gradle.kts ./
RUN chmod +x gradlew && ./gradlew --no-daemon dependencies || true

COPY src ./src
RUN ./gradlew --no-daemon installDist

FROM eclipse-temurin:17-jre-jammy AS runtime
RUN groupadd -r jmeter && useradd -r -g jmeter -m jmeter \
    && mkdir -p /opt/jmeter-mcp-server /workspace \
    && chown -R jmeter:jmeter /opt/jmeter-mcp-server /workspace

COPY --from=builder --chown=jmeter:jmeter /src/build/install/jmeter-mcp-server /opt/jmeter-mcp-server

USER jmeter
WORKDIR /workspace

ENV JMETER_MCP_WORKSPACE=/workspace \
    JMETER_MCP_ALLOW_SCRIPTING=false \
    JMETER_MCP_MAX_THREADS=200 \
    JMETER_MCP_MAX_DURATION_SEC=600 \
    JMETER_MCP_MAX_CONCURRENT_RUNS=3

EXPOSE 8090

ENTRYPOINT ["/opt/jmeter-mcp-server/bin/jmeter-mcp-server"]
