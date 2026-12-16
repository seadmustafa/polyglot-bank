# syntax=docker/dockerfile:1
# Build from the repository root: docker build -f services/customer-service/Dockerfile .
FROM eclipse-temurin:25-jdk-noble AS build
ARG GRADLE_VERSION=9.9.4
# Verified download: BuildKit checks the published SHA-256 before the layer is used.
# checkov:skip=CKV_DOCKER_4: ADD fetches a remote file and verifies its checksum; COPY cannot.
ADD --checksum=sha256:b2e9488498a2495d12f499d55c9a16fc48b1961ef051d384e13276e333de9f9b \
    https://services.gradle.org/distributions/gradle-${GRADLE_VERSION}-bin.zip /tmp/gradle.zip
WORKDIR /opt
RUN jar xf /tmp/gradle.zip && rm /tmp/gradle.zip
WORKDIR /workspace
# Dependencies first: this layer is reused from the build cache until a build file changes, so
# most builds download nothing from Maven Central.
COPY settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle/libs.versions.toml gradle/
COPY services/ledger-service/build.gradle.kts services/ledger-service/
COPY services/payment-service/build.gradle.kts services/payment-service/
COPY services/customer-service/build.gradle.kts services/customer-service/
# One retry: Maven Central answers 429 to bursts of parallel CI builds.
RUN sh /opt/gradle-${GRADLE_VERSION}/bin/gradle :services:customer-service:dependencies -q --no-daemon --no-configuration-cache >/dev/null \
    || (sleep 60 && sh /opt/gradle-${GRADLE_VERSION}/bin/gradle :services:customer-service:dependencies -q --no-daemon --no-configuration-cache >/dev/null)
COPY . .
RUN sh /opt/gradle-${GRADLE_VERSION}/bin/gradle :services:customer-service:bootJar -x test --no-daemon --no-configuration-cache \
    && java -Djarmode=tools -jar services/customer-service/build/libs/app.jar extract --layers --launcher --destination /out

FROM eclipse-temurin:25-jre-noble
# Apply Ubuntu security fixes published after the base image was built. CI passes the
# date as SECURITY_REFRESH, so a cached layer never keeps fixes out for more than a day.
ARG SECURITY_REFRESH=local
RUN echo "security fixes as of ${SECURITY_REFRESH}" \
    && apt-get update \
    && apt-get upgrade -y --no-install-recommends \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid app --no-create-home app
WORKDIR /app
# Layers ordered from least to most frequently changed, for cache reuse.
COPY --from=build --chown=app:app /out/dependencies/ ./
COPY --from=build --chown=app:app /out/spring-boot-loader/ ./
COPY --from=build --chown=app:app /out/snapshot-dependencies/ ./
COPY --from=build --chown=app:app /out/application/ ./
USER 10001:10001
EXPOSE 8081
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
