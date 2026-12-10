# syntax=docker/dockerfile:1

FROM eclipse-temurin:25-jdk-alpine@sha256:22edbb1021420ae6e248519d1af07577742314d67d4c60fcbb2e285b7e47fa78 AS build
WORKDIR /src
ARG GIT_SHA=unknown
ARG BUILD_DATE=
ENV GIT_SHA=${GIT_SHA}
ENV BUILD_DATE=${BUILD_DATE}
COPY gradlew gradlew.bat settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
COPY src src
RUN chmod +x gradlew \
    && BUILD_DATE="${BUILD_DATE:-$(date -u +%Y%m%d%H)}" \
    && export BUILD_DATE \
    && ./gradlew buildFatJar --no-daemon -PbuildInfoSha="${GIT_SHA}" -PbuildInfoDate="${BUILD_DATE}"

FROM bellsoft/liberica-openjre-alpine-musl:21@sha256:cb0d8e5b79aa25aef8abad558d3ce19a4cf1d8ba99a51036ff34e8b46408aabe
WORKDIR /app
RUN addgroup -S app && adduser -S -u 10001 -G app appuser
COPY --from=build /src/build/libs/gnotifier-all.jar /app/app.jar
RUN mkdir -p /app/data && chown appuser:app /app/data
ENV TELEGRAM_THREADS_FILE=/app/data/threads.json
USER 10001
EXPOSE 8080
ENTRYPOINT ["java", "-XX:+UseSerialGC", "-Xms32m", "-Xmx128m", "-jar", "/app/app.jar"]
