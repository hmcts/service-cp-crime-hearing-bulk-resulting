# See ci-build-publish.yml which sets baseImage=hmcts/apm-services:25-jre and agentDemand:ubuntu-j25
# azure pipeline replaces $BASE_IMAGE with crmdvrepo01.azurecr.io + $baseImage
# This image has the hmcts self signing certificate authority added to truststore so we dont need to worry about about the certs
# If pulling this locally we need to authenticate to acr ... az login; az acr login -n crmdvrepo01
ARG BASE_IMAGE
FROM ${BASE_IMAGE:-eclipse-temurin:25-jre}

# install curl for debugging; take openssl past the base image's for CVE-2026-84782, and apt and
# libbrotli1 past the base image's for CVE-2026-109518 and CVE-2026-111497, and glibc (libc-bin,
# libc6, locales) past the base image's for CVE-2026-136270, until the base image is rebuilt with
# them. apt's own libapt-pkg dependency comes along with it: naming that library package
# explicitly broke on this image, where it is not a directly installable package name.
RUN apt-get update \
    && apt-get install -y curl \
    && apt-get install -y --only-upgrade openssl libssl3t64 apt libbrotli1 libc-bin libc6 locales \
    && rm -rf /var/lib/apt/lists/*

# run as non-root ... group and user "app"
RUN groupadd -r app && useradd -r -g app app
WORKDIR /app

# ---- Application files ----
# Only the entrypoint: the rest of docker/ is the local compose stack's configuration.
COPY docker/startup.sh /app/
COPY build/libs/*.jar /app/
# The agent config reads the connection string from APPLICATIONINSIGHTS_CONNECTION_STRING.
# The per-environment value is mounted from Key Vault by the Secrets Store CSI driver and
# exported into the container environment; it is never baked into the image.
COPY lib/applicationinsights.json /app/

USER app
ENTRYPOINT ["/bin/sh","./startup.sh"]