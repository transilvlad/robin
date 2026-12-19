# Standalone Robin MTA image.
# The robin-build stage is shared verbatim with .perf/robin-dovecot-lda/robin.Dockerfile for build cache reuse.

# ============================================================================
# STAGE: robin-build
# Maven build stage
# ============================================================================
FROM maven:3.9.9-amazoncorretto-21-debian AS robin-build

WORKDIR /usr/src/robin
COPY pom.xml .

# Download dependencies with cache mount
RUN --mount=type=cache,target=/root/.m2,id=robin-m2 \
    --mount=type=cache,target=/root/.cache,id=robin-cache \
    mvn -B -q -e dependency:go-offline

# Build project
COPY src ./src
RUN --mount=type=cache,target=/root/.m2,id=robin-m2 \
    --mount=type=cache,target=/root/.cache,id=robin-cache \
    mvn -B -q clean package -Dmaven.test.skip=true

# Keep development fixtures out of production image layers when omitted.
FROM robin-build AS robin-config
ARG INCLUDE_CFG=true
COPY cfg /tmp/cfg/
RUN mkdir -p /runtime/cfg && \
    if [ "$INCLUDE_CFG" = "true" ]; then \
      cp -R /tmp/cfg/. /runtime/cfg/; \
      cp /usr/src/robin/src/test/resources/keystore.jks /runtime/keystore.jks; \
    fi

# ============================================================================
# STAGE: production
# Distroless Java runtime: no shell or package manager, so use exec forms only.
# Pinned multi-arch index of gcr.io/distroless/java21-debian13 (Temurin 21.0.13.1); bump deliberately.
# Runs as root so the SMTP listeners can bind ports 25, 465 and 587.
# ============================================================================
FROM gcr.io/distroless/java21-debian13@sha256:e5ddc8b22604bf842e43e0e3cc6694da4c3440714749121f024e2ee1d1808539 AS production

# Copy Robin artifacts from build stage
COPY --from=robin-build /usr/src/robin/target/classes/lib /usr/local/robin/lib
COPY --from=robin-build /usr/src/robin/target/robin.jar /usr/local/robin/robin.jar
COPY --from=robin-config /runtime/ /usr/local/robin/

# Expose SMTP and API ports
EXPOSE 25 465 587 8080 8090

# Built-in health check: exits 0 only when /health on the API port reports UP (see doc/user/server.md).
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --start-interval=2s --retries=3 \
    CMD ["/usr/bin/java", "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-Xms8m", "-Xmx16m", "-XX:-UsePerfData", \
         "-cp", "/usr/local/robin/robin.jar:/usr/local/robin/lib/*", \
         "com.mimecast.robin.Main", "--health", "/usr/local/robin/cfg/"]

# Run Robin MTA; override CMD to pass a different mode or configuration directory.
# The heap follows the container memory limit (60% leaves room for metaspace,
# threads, buffers and the health check JVM). Explicit -Xms/-Xmx values in
# JAVA_TOOL_OPTIONS override these percentages.
ENTRYPOINT ["/usr/bin/java", "-server", "-XX:InitialRAMPercentage=15", "-XX:MaxRAMPercentage=60", \
            "-Dlog4j.configurationFile=/usr/local/robin/cfg/log4j2.xml", \
            "-cp", "/usr/local/robin/robin.jar:/usr/local/robin/lib/*", \
            "com.mimecast.robin.Main"]
CMD ["--server", "/usr/local/robin/cfg/"]
