# syntax=docker/dockerfile:1.7
FROM node:22.23.5-slim@sha256:be979e5523c76fa4d5ca4ebd3099078f220aa47ec39c48ad5b5df9314debd6eb AS frontend-deps
ARG NPM_REGISTRY=https://registry.npmjs.org/
WORKDIR /fe
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --registry "$NPM_REGISTRY"

FROM frontend-deps AS frontend-lint
COPY frontend/ ./
RUN npm run lint -- --max-warnings=0 && npm test

FROM frontend-deps AS frontend-build
COPY frontend/ ./
RUN npm run build

FROM maven:3.9.11-eclipse-temurin-17@sha256:e4a7ace3dc0d645ed97f8d9ad0b0d3f0b14fa8d150138f27f116d7105a639b82 AS backend-source
ARG MAVEN_MIRROR_URL=https://repo.maven.apache.org/maven2
WORKDIR /app
COPY backend/pom.xml backend/maven-settings.xml ./
RUN mvn -B -s maven-settings.xml dependency:go-offline
COPY backend/src ./src

FROM backend-source AS backend-test
RUN mvn -B -s maven-settings.xml test

FROM backend-source AS build
COPY --from=frontend-build /fe/dist ./target/generated-frontend
# Package with backend tests enabled and require the frontend lint/test stage.
RUN --mount=from=frontend-lint,source=/fe,target=/frontend-check,ro \
    mvn -B -s maven-settings.xml package

FROM eclipse-temurin:17.0.21.1_2-jre-noble@sha256:01fbc1a9e611a4a5e40655d434de8675525349213fc1a8211bb4fca16886876e
ARG UBUNTU_APT_MIRROR=https://azure.archive.ubuntu.com/ubuntu
# Use the Azure Ubuntu archive for amd64 and HTTPS for all Ubuntu sources.
RUN sed -E -i \
    -e 's#^URIs: https?://(archive|security)\.ubuntu\.com/ubuntu/?$#URIs: '"${UBUNTU_APT_MIRROR%/}"'/#' \
    -e 's#^URIs: http://#URIs: https://#' \
    /etc/apt/sources.list.d/ubuntu.sources \
    && apt-get -o Acquire::Retries=3 -o Acquire::https::Timeout=15 update --error-on=any \
    && apt-get -o Acquire::Retries=3 -o Acquire::https::Timeout=15 install -y --no-install-recommends \
    libc-bin libc6 locales \
    ffmpeg=7:6.1.1-3ubuntu5 fonts-noto-cjk python3 curl libstdc++6 \
    && rm -rf /var/lib/apt/lists/*
ADD --checksum=sha256:e8665ed64d6b9172773e812f891fb707a0cb1ee8d9ef4fc1acb00cabee4c5256 \
    https://github.com/yt-dlp/yt-dlp/releases/download/2026.11.23/yt-dlp /usr/local/bin/yt-dlp
COPY --from=frontend-deps /usr/local/bin/node /usr/local/bin/node
RUN chmod 0755 /usr/local/bin/yt-dlp \
    && groupadd -g 10001 translator && useradd -M -u 10001 -g translator translator \
    && install -d -o translator -g translator /app/temp \
    && node --version && yt-dlp --version && ffmpeg -version

WORKDIR /app
COPY --from=build /app/target/bili-translator-0.0.1-SNAPSHOT.jar app.jar
USER 10001:10001
EXPOSE 8000
ENTRYPOINT ["java", "-jar", "app.jar"]
