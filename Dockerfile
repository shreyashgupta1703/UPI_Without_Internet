# syntax=docker/dockerfile:1.7
# ------------------------------------------------------------------------------------------------
# Stage 1: build the jar with the Maven wrapper. Dependencies are cached between builds (BuildKit
# cache mount), so only changed sources are recompiled.
# ------------------------------------------------------------------------------------------------
FROM eclipse-temurin:25-jdk AS build
WORKDIR /workspace
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q dependency:go-offline
COPY src src
# Tests run in CI (and locally); the image build only packages. See .github/workflows/ci.yml.
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q -DskipTests package

# ------------------------------------------------------------------------------------------------
# Stage 2: minimal runtime. JRE only, non-root user, no build tools, no secrets.
# ------------------------------------------------------------------------------------------------
FROM eclipse-temurin:25-jre-alpine
RUN addgroup -S -g 10001 app && adduser -S -u 10001 -G app app
WORKDIR /app
COPY --from=build --chown=app:app /workspace/target/upi-mesh.jar /app/upi-mesh.jar
USER 10001:10001

# 8080 = public API. 8081 = Actuator (health/metrics): keep it on the internal network, never publish it.
EXPOSE 8080 8081

# Container-aware heap sizing; die (and be restarted) on OutOfMemoryError instead of limping along.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError" \
    SPRING_PROFILES_ACTIVE=prod

# Ready = the app is up AND can reach its database (readiness group: readinessState + db).
HEALTHCHECK --interval=15s --timeout=3s --start-period=60s --retries=5 \
  CMD wget -qO- http://127.0.0.1:8081/actuator/health/readiness | grep -q '"status":"UP"' || exit 1

ENTRYPOINT ["java", "-jar", "/app/upi-mesh.jar"]
