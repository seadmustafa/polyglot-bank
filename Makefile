# Polyglot Bank developer entry points. Run `make help` for the list.
COMPOSE := docker compose --env-file .env -f platform/compose/compose.yaml

.DEFAULT_GOAL := help
.PHONY: help env up up-all down clean init test test-go test-rust test-python test-web test-jvm e2e chaos perf perf-fraud perf-sessions check-slos check-traces dast helm-check reconcile replay-dlq train-fraud-model lint-contracts scan

help: ## Show this help
	@grep -hE '^[a-zA-Z_-]+:.*?## ' $(MAKEFILE_LIST) | awk 'BEGIN {FS = ":.*?## "}; {printf "  \033[36m%-16s\033[0m %s\n", $$1, $$2}'

env: ## Create .env with random secrets, or add any new ones to an existing .env
	./scripts/generate-env.sh

up: ## Start the infrastructure (Postgres, Kafka, Keycloak, Vault, observability)
	$(COMPOSE) up -d --wait postgres valkey kafka schema-registry kafka-connect keycloak vault otel-lgtm mailpit
	$(MAKE) init

APPS := customer-service payment-service ledger-service fraud-service insights-service notification-service edge-gateway web-app

up-all: ## Start the infrastructure and every service (web app on http://localhost:5173)
	$(COMPOSE) up -d --wait postgres valkey kafka schema-registry kafka-connect keycloak vault otel-lgtm mailpit
	$(COMPOSE) run --rm kafka-init
	$(COMPOSE) run --rm schema-registry-init
	$(COMPOSE) --profile apps up -d --build --wait $(APPS)
	$(MAKE) init

init: ## Create Kafka topics and the Vault transit key (idempotent)
	$(COMPOSE) run --rm kafka-init
	$(COMPOSE) run --rm schema-registry-init
	$(COMPOSE) run --rm kafka-connect-init
	$(COMPOSE) run --rm vault-init

down: ## Stop everything, keep data
	$(COMPOSE) --profile apps down

clean: ## Stop everything and delete all data volumes
	$(COMPOSE) --profile apps down -v

test: test-go test-rust test-python test-web test-jvm ## Run every service's tests

test-go:
	cd libs/go-platform && go test -race ./...
	cd services/edge-gateway && go test -race ./...
	cd services/notification-service && go test -race ./...

test-rust:
	cd services/fraud-service && cargo test --locked

test-python:
	cd services/insights-service && uv run pytest
	cd ml/fraud-model && uv run pytest

test-web:
	cd apps/web-app && pnpm install --frozen-lockfile && pnpm test

test-jvm:
	gradle build

e2e: ## Run the Playwright journeys against a running stack (make up-all first)
	cd tests/e2e && pnpm install --frozen-lockfile && pnpm exec playwright install chromium && \
	  set -a && . ../../.env && set +a && pnpm test

chaos: ## Stop the ledger and Kafka during transfers and check nothing is lost (make up-all first)
	cd tests/e2e && pnpm install --frozen-lockfile && pnpm exec playwright install chromium && \
	  set -a && . ../../.env && set +a && CHAOS=1 COMPOSE="$(COMPOSE) --profile apps" pnpm exec playwright test tests/chaos.spec.ts

perf: ## Load test at the SLOs, then check the SLOs and traces (make up-all; PROFILE=smoke|ci|full)
	./scripts/k6.sh fraud.js
	./scripts/k6.sh transfers.js
	./scripts/k6.sh sessions.js
	$(MAKE) check-slos check-traces

perf-fraud: ## Load fraud-service's ScoreTransfer over gRPC alone (PROFILE=smoke|ci|full)
	./scripts/k6.sh fraud.js

perf-sessions: ## Hold many signed-in sessions at the gateway (PROFILE=full is 10,000)
	./scripts/k6.sh sessions.js

dast: ## OWASP ZAP baseline and API scan as a signed-in customer (make up-all; see docs/security/dast.md)
	./scripts/dast.sh

helm-check: ## Lint the Helm chart and validate its manifests (needs helm and kubeconform)
	./scripts/check-helm.sh

check-slos: ## Check that every SLO kept its error budget over the run (30 minutes; 2 hours with PROFILE=full)
	./scripts/check-slos.sh

check-traces: ## Check that one transfer is one trace across every service
	./scripts/check-traces.sh

train-fraud-model: ## Retrain the fraud model on synthetic data, gate it and write it to fraud-service
	cd ml/fraud-model && uv run fraud-model train && uv run fraud-model check

reconcile: ## Check that the read side (insights) matches the ledger, account by account
	./scripts/reconcile.sh

replay-dlq: ## Send dead-lettered events back for another try: make replay-dlq TOPIC=payment.events
	@test -n "$(TOPIC)" || (echo "usage: make replay-dlq TOPIC=payment.events" && exit 1)
	@# ledger.events dead letters belong to the read side; they go back to its retry topic only.
	@if [ "$(TOPIC)" = "ledger.events" ]; then \
	  $(COMPOSE) --profile apps run --rm insights-service replay-dlq; \
	else \
	  $(COMPOSE) --profile apps run --rm notification-service replay-dlq $(TOPIC); \
	fi

lint-contracts: ## Lint OpenAPI, Protobuf and Avro contracts
	cd contracts && pnpm install --frozen-lockfile && pnpm lint
	uvx --with fastavro python contracts/avro/tools/validate.py

scan: ## Local security scans (needs trivy and semgrep installed)
	trivy fs --scanners vuln,secret,misconfig --severity HIGH,CRITICAL .
	semgrep scan --config p/default --config p/owasp-top-ten --error
