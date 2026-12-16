# syntax=docker/dockerfile:1
FROM rust:1-slim-trixie AS build
WORKDIR /src/services/fraud-service
# Cache dependencies separately from the source.
COPY services/fraud-service/Cargo.toml services/fraud-service/Cargo.lock ./
COPY services/fraud-service/build.rs ./
COPY contracts/proto /src/contracts/proto
# The manifest names a benchmark target, so it needs a file to point at; benches are not built.
RUN mkdir src benches && echo "fn main() {}" > src/main.rs && touch src/lib.rs \
    && echo "fn main() {}" > benches/scoring.rs \
    && cargo build --release --locked && rm -rf src
# The ONNX model from ml/fraud-model is compiled into the binary (ADR 0012).
COPY services/fraud-service/models ./models
COPY services/fraud-service/src ./src
RUN touch src/main.rs src/lib.rs && cargo build --release --locked

# Distroless with glibc, non-root, no shell.
FROM gcr.io/distroless/cc-debian13:nonroot
COPY --from=build /src/services/fraud-service/target/release/fraud-service /app
USER 65532:65532
EXPOSE 8084 9090
ENTRYPOINT ["/app"]
