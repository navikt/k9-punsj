FROM ghcr.io/navikt/sif-baseimages/java-chainguard-25:2026.12.17.1429Z
LABEL org.opencontainers.image.source=https://github.com/navikt/k9-punsj

WORKDIR /app
COPY target/*.jar app.jar
