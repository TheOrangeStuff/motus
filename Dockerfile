# Mōtus server image. Built by GitHub Actions for amd64 + arm64 and published to ghcr.io.
FROM --platform=$BUILDPLATFORM eclipse-temurin:17-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
COPY shared shared
COPY server server
ENV MOTUS_SKIP_ANDROID=1
RUN ./gradlew :server:installDist --no-daemon -q

FROM eclipse-temurin:17-jre
LABEL org.opencontainers.image.source="https://github.com/TheOrangeStuff/motus" \
      org.opencontainers.image.description="Mōtus server: stores and charts OBD2 car data from the Mōtus Android app" \
      org.opencontainers.image.licenses="MIT"
COPY --from=build /src/server/build/install/server /app
RUN mkdir -p /data && chmod 777 /data
ENV MOTUS_DATA_DIR=/data MOTUS_PORT=8080 JAVA_OPTS="-Xmx256m -XX:+UseSerialGC"
VOLUME /data
EXPOSE 8080
ENTRYPOINT ["/app/bin/server"]
