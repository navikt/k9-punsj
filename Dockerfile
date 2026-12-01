FROM ghcr.io/navikt/sif-baseimages/java-chainguard-25:2026.12.01.0744Z
LABEL org.opencontainers.image.source=https://github.com/navikt/k9-punsj

WORKDIR /app
COPY target/*.jar app.jar
