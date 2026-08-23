# eclipse-temurin:21-jdk-jammy
FROM eclipse-temurin:22-jdk-jammy@sha256:d8e6ba486df17bf758888d2b1b608133d1eedca8daf69d3fc6bf78d8be81e07e AS build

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
FROM eclipse-temurin:22-jre-jammy@sha256:dbcae8b5dd4d63f81739a538ec2c09797735f04a21d814f9071b62f018326043 AS runtime

RUN apt-get update \
    && apt-get install --yes --no-install-recommends ca-certificates curl \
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
