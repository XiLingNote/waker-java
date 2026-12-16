# syntax=docker/dockerfile:1
# Multi-stage ARM64 / multi-arch production image for Waker Java Console + Nginx AG-UI Gateway

FROM node:22.14.0-alpine3.21 AS builder
WORKDIR /app

COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci

COPY frontend/ ./
RUN npm run build

FROM nginx:1.27.4-alpine3.21
LABEL org.opencontainers.image.title="waker-java-frontend" \
      org.opencontainers.image.version="0.1.0" \
      org.opencontainers.image.description="Waker Java AG-UI Console & Nginx Reverse Proxy"

RUN apk add --no-cache curl \
    && rm -f /etc/nginx/conf.d/default.conf

ENV WAKER_BACKEND_UPSTREAM=waker-server:8010 \
    NGINX_ENVSUBST_FILTER=^WAKER_

COPY deploy/nginx.conf /etc/nginx/templates/default.conf.template
COPY --from=builder /app/dist /usr/share/nginx/html

EXPOSE 80

HEALTHCHECK --interval=15s --timeout=5s --start-period=10s --retries=3 \
    CMD curl -fsS "http://127.0.0.1:80/health" >/dev/null || exit 1
