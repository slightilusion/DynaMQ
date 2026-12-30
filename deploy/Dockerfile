# Stage 1: Build shaded JAR inside Docker (no host-built artifacts required)
FROM maven:3.9.9-eclipse-temurin-17 AS builder

WORKDIR /build

COPY pom.xml .
RUN mvn -B dependency:go-offline

COPY src ./src
RUN mvn -B clean package -DskipTests

# Stage 2: Minimal non-root runtime image
FROM eclipse-temurin:17-jre

WORKDIR /app

# Install curl for health checks and create dedicated non-root user
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -r -g 1001 dynamq \
    && useradd -r -u 1001 -g dynamq -d /app -s /sbin/nologin dynamq \
    && chown -R dynamq:dynamq /app

# Copy runtime shaded JAR and configuration files
COPY --from=builder --chown=dynamq:dynamq /build/target/DynaMQ-*.jar /app/app.jar
COPY --from=builder --chown=dynamq:dynamq /build/src/main/resources/application.yml /app/application.yml
COPY --from=builder --chown=dynamq:dynamq /build/src/main/resources/cluster.xml /app/cluster.xml

# JVM optimization for high-concurrency MQTT
ENV JAVA_OPTS="-Xms512m -Xmx1g \
    -XX:+UseZGC \
    -XX:MaxDirectMemorySize=256m \
    -Dio.netty.recycler.maxCapacityPerThread=0 \
    -Dio.netty.leakDetection.level=disabled"

EXPOSE 1883 8883 8083 8080 9090

HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
    CMD curl -fsS http://localhost:8080/health || exit 1

USER dynamq

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
