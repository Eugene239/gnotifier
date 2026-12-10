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

FROM bellsoft/liberica-openjre-alpine-musl:27@sha256:f61da29bd45cdbae7525ba2e8a82509664a7ffda543e95e093c1ebaac3cf3703
WORKDIR /app
RUN addgroup -S app && adduser -S -u 10001 -G app appuser
COPY --from=build /src/build/libs/gnotifier-all.jar /app/app.jar
RUN mkdir -p /app/data && chown appuser:app /app/data
ENV TELEGRAM_THREADS_FILE=/app/data/threads.json
USER 10001
EXPOSE 8080
ENTRYPOINT ["java", "-XX:+UseSerialGC", "-Xms32m", "-Xmx128m", "-jar", "/app/app.jar"]
