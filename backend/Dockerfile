# syntax=docker/dockerfile:1.7
FROM node:22.23.5-slim@sha256:be979e5523c76fa4d5ca4ebd3099078f220aa47ec39c48ad5b5df9314debd6eb AS frontend
WORKDIR /fe
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

FROM maven:3.9.11-eclipse-temurin-17@sha256:e4a7ace3dc0d645ed97f8d9ad0b0d3f0b14fa8d150138f27f116d7105a639b82 AS build
WORKDIR /app
COPY backend/pom.xml .
RUN mvn dependency:go-offline -B
COPY backend/src ./src
COPY --from=frontend /fe/dist ./src/main/resources/static
RUN mvn package -B

FROM eclipse-temurin:17.0.21.1_2-jre-noble@sha256:01fbc1a9e611a4a5e40655d434de8675525349213fc1a8211bb4fca16886876e
# Use the Azure Ubuntu archive for amd64 and HTTPS for all Ubuntu sources.
RUN sed -E -i \
    -e 's#^URIs: https?://(archive|security)\.ubuntu\.com/#URIs: https://azure.archive.ubuntu.com/#' \
    -e 's#^URIs: http://#URIs: https://#' \
    /etc/apt/sources.list.d/ubuntu.sources \
    && apt-get -o Acquire::Retries=3 -o Acquire::https::Timeout=15 update --error-on=any \
    && apt-get -o Acquire::Retries=3 -o Acquire::https::Timeout=15 install -y --no-install-recommends \
    ffmpeg=7:6.1.1-3ubuntu5 fonts-noto-cjk python3 curl libstdc++6 \
    && rm -rf /var/lib/apt/lists/*
ADD --checksum=sha256:e8665ed64d6b9172773e812f891fb707a0cb1ee8d9ef4fc1acb00cabee4c5256 \
    https://github.com/yt-dlp/yt-dlp/releases/download/2026.11.23/yt-dlp /usr/local/bin/yt-dlp
COPY --from=frontend /usr/local/bin/node /usr/local/bin/node
RUN chmod 0755 /usr/local/bin/yt-dlp \
    && groupadd -g 10001 translator && useradd -M -u 10001 -g translator translator \
    && install -d -o translator -g translator /app/temp \
    && node --version && yt-dlp --version && ffmpeg -version

WORKDIR /app
COPY --from=build /app/target/bili-translator-0.0.1-SNAPSHOT.jar app.jar
USER 10001:10001
EXPOSE 8000
ENTRYPOINT ["java", "-jar", "app.jar"]
