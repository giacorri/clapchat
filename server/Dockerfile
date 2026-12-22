# Clapchat companion server. Build from the repository root:
#   docker build -f server/Dockerfile -t clapchat-server .
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
COPY shared shared
COPY server server
COPY composeApp/src/commonMain/composeResources composeApp/src/commonMain/composeResources
RUN ./gradlew --no-daemon -q -Pclapchat.serverOnly=true :server:installDist

# Speech recognition and subject tracking for the server tools (server/tools/requirements.txt).
FROM eclipse-temurin:21-jre AS python
RUN apt-get update && apt-get install -y --no-install-recommends python3 python3-venv \
 && rm -rf /var/lib/apt/lists/*
COPY server/tools/requirements.txt /tmp/requirements.txt
RUN python3 -m venv /opt/venv \
 && /opt/venv/bin/pip install --no-cache-dir --disable-pip-version-check -r /tmp/requirements.txt \
 && /opt/venv/bin/pip uninstall -y pip \
 && find /opt/venv -name __pycache__ -prune -exec rm -rf {} +

FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg python3 fontconfig fonts-dejavu-core \
 && rm -rf /var/lib/apt/lists/*
COPY --from=python /opt/venv /opt/venv
COPY --from=build /src/server/build/install/clapchat-server /opt/clapchat
# uid 1000 already exists in the base image; it also matches the usual owner of bind-mounted folders.
RUN mkdir -p /data /media && chown 1000:1000 /data /media
USER 1000:1000
# Speech models are downloaded on first use into the data folder, so they survive image updates.
ENV CLAPCHAT_DATA_DIR=/data CLAPCHAT_MEDIA_DIR=/media CLAPCHAT_PORT=8790 \
    CLAPCHAT_PYTHON=/opt/venv/bin/python HF_HOME=/data/models
EXPOSE 8790
VOLUME ["/data", "/media"]
HEALTHCHECK --interval=30s --timeout=5s CMD ["sh", "-c", "exec 3<>/dev/tcp/127.0.0.1/8790"]
ENTRYPOINT ["/opt/clapchat/bin/clapchat-server"]
