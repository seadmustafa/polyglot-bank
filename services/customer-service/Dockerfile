# syntax=docker/dockerfile:1
# Build from the repository root: docker build -f services/customer-service/Dockerfile .
FROM gradle:9.9.4-jdk25-noble AS build
WORKDIR /workspace
COPY --chown=gradle:gradle . .
RUN gradle :services:customer-service:bootJar -x test --no-daemon --no-configuration-cache \
    && java -Djarmode=tools -jar services/customer-service/build/libs/app.jar extract --layers --launcher --destination /out

FROM eclipse-temurin:25-jre-noble
RUN groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid app --no-create-home app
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
