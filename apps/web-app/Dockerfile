# syntax=docker/dockerfile:1
FROM node:24-alpine AS build
WORKDIR /app
# Node 25 and later ship without corepack, which installs the pnpm version package.json names.
RUN npm install --global corepack@0.37.0 && corepack enable
COPY package.json pnpm-lock.yaml ./
RUN pnpm install --frozen-lockfile
COPY . .
RUN pnpm build

# Unprivileged nginx: runs as uid 101, listens on 8080.
FROM nginxinc/nginx-unprivileged:1.31-alpine
# Pick up OS security fixes published after the base image was built. CI passes the date as
# SECURITY_REFRESH, so a cached layer never keeps fixes out for more than a day.
USER root
ARG SECURITY_REFRESH=local
# hadolint ignore=DL3017
RUN echo "security fixes as of ${SECURITY_REFRESH}" && apk upgrade --no-cache
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY security-headers.conf /etc/nginx/snippets/security-headers.conf
COPY --from=build /app/dist /usr/share/nginx/html
USER 101
EXPOSE 8080
