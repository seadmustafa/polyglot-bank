# syntax=docker/dockerfile:1
# Build from the repository root: docker build -f services/notification-service/Dockerfile .
FROM golang:1.27-alpine AS build
WORKDIR /src
# Module files first, so dependency downloads are cached until they change.
COPY libs/go-platform/ libs/go-platform/
COPY services/notification-service/go.mod services/notification-service/go.sum* services/notification-service/
WORKDIR /src/services/notification-service
RUN go mod download
COPY services/notification-service/ ./
RUN CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/app ./cmd/notification-service

# Distroless, static, non-root: no shell and no package manager to exploit.
FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/app /app
USER 65532:65532
EXPOSE 8086
ENTRYPOINT ["/app"]
