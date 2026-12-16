# eclipse-temurin:21-jdk-jammy
FROM eclipse-temurin:21-jdk-jammy@sha256:9d8dcf999b0bce2453e913823595a5ff2a4e8e9e5d5241b45280d0ff069818ec AS build

WORKDIR /workspace

COPY gradlew settings.gradle.kts build.gradle.kts gradle.lockfile ./
COPY gradle ./gradle
RUN chmod 0755 gradlew

COPY src/main ./src/main

RUN ./gradlew --no-daemon clean bootJar \
    && test "$(find build/libs -maxdepth 1 -type f -name '*.jar' ! -name '*-plain.jar' | wc -l)" -eq 1 \
    && find build/libs -maxdepth 1 -type f -name '*.jar' ! -name '*-plain.jar' \
        -exec cp '{}' /workspace/duit-api.jar ';'

# eclipse-temurin:21-jre-jammy
FROM eclipse-temurin:21-jre-jammy@sha256:a8bff88f760e87e0c8844f8461f807c203fd5e8f78c951c843024647e965eaf5 AS runtime

RUN apt-get update \
    && apt-get install --yes --no-install-recommends ca-certificates curl libc-bin libc6 locales \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system --gid 10001 duit \
    && useradd --system --uid 10001 --gid duit --home-dir /app --shell /usr/sbin/nologin duit

WORKDIR /app

COPY --from=build --chown=duit:duit /workspace/duit-api.jar /app/duit-api.jar
RUN install -d -o duit -g duit -m 0750 /app/uploads/assets \
    && install -d -o duit -g duit -m 0700 /app/privacy-exports

ENV JAVA_TOOL_OPTIONS="-XX:InitialRAMPercentage=20.0 -XX:MaxRAMPercentage=60.0 -XX:MaxMetaspaceSize=192m -XX:MaxDirectMemorySize=128m -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError" \
    LANG=C.UTF-8

USER duit

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=5 \
    CMD ["curl", "--fail", "--silent", "--show-error", "http://127.0.0.1:8080/actuator/health"]

STOPSIGNAL SIGTERM

ENTRYPOINT ["java", "-jar", "/app/duit-api.jar"]
