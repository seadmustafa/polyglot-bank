# syntax=docker/dockerfile:1
# Build from the repository root: docker build -f services/edge-gateway/Dockerfile .
FROM golang:1.27-alpine AS build
WORKDIR /src
# Module files first, so dependency downloads are cached until they change.
COPY libs/go-platform/ libs/go-platform/
COPY services/edge-gateway/go.mod services/edge-gateway/go.sum* services/edge-gateway/
WORKDIR /src/services/edge-gateway
RUN go mod download
COPY services/edge-gateway/ ./
RUN CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/app ./cmd/edge-gateway

# Distroless, static, non-root: no shell and no package manager to exploit.
FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/app /app
USER 65532:65532
EXPOSE 8080
ENTRYPOINT ["/app"]
