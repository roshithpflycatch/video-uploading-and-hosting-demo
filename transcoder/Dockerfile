FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2 mvn -B -q dependency:go-offline
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -DskipTests -DskipITs package

FROM eclipse-temurin:21-jre-jammy
RUN apt-get update \
 && apt-get install -y --no-install-recommends ffmpeg curl \
 && rm -rf /var/lib/apt/lists/* \
 && useradd --system --create-home --uid 10001 app \
 && mkdir -p /tmp/transcode && chown app /tmp/transcode
WORKDIR /app
COPY --from=build /build/target/transcoder.jar app.jar
USER app
ENV JAVA_OPTS="-XX:MaxRAMPercentage=40 -XX:+ExitOnOutOfMemoryError"
HEALTHCHECK --interval=5s --timeout=3s --start-period=20s --retries=20 \
  CMD curl -fsS http://127.0.0.1:8081/actuator/health || exit 1
# `exec` so SIGTERM reaches the JVM (graceful shutdown hands running jobs back to the queue)
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
