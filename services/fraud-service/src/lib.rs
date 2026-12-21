//! Fraud service: scores every transfer before money is reserved.
//!
//! Health and build information use HTTP; transfer decisions use the gRPC contract.
//! Each transfer gets the higher of two scores: the deterministic rules and the ONNX model
//! trained in `ml/fraud-model` (ADR 0012).

pub mod features;
pub mod model;
pub mod telemetry;

use std::collections::{HashMap, VecDeque};
use std::sync::Arc;
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Instant;

use axum::extract::State;
use axum::http::{HeaderValue, StatusCode, header};
use axum::response::{IntoResponse, Response};
use axum::routing::get;
use axum::{Json, Router, middleware};
use opentelemetry::KeyValue;
use opentelemetry::metrics::{Counter, Histogram};
use opentelemetry::trace::TraceContextExt;
use serde::Serialize;
use time::OffsetDateTime;
use time::format_description::well_known::Rfc3339;
use tonic::{Request, Response as GrpcResponse, Status as GrpcStatus};
use tracing::field::Empty;
use tracing_opentelemetry::OpenTelemetrySpanExt;

use crate::features::{History, TransferFacts, features};
use crate::model::FraudModel;

#[allow(clippy::all, clippy::pedantic)]
pub mod fraud {
    tonic::include_proto!("polyglotbank.fraud.v1");
}

/// Scores at or above this are held for an analyst.
pub const REVIEW_THRESHOLD: f64 = 0.4;
/// Scores at or above this stop the transfer.
pub const DECLINE_THRESHOLD: f64 = 0.8;
/// Version of the rule set in [`rules`].
pub const RULES_VERSION: &str = "1";
/// Reported when the model could not score a transfer and the rules decided alone.
pub const RULES_ONLY: &str = "rules-only-1";
/// Decisions remembered for idempotent retries when `FRAUD_DECISION_CACHE_SIZE` is not set.
pub const DEFAULT_DECISION_CACHE_SIZE: usize = 100_000;

/// Build metadata returned by `/info`.
#[derive(Clone, Debug, Serialize, PartialEq, Eq)]
pub struct Info {
    pub service: String,
    pub version: String,
}

#[derive(Debug, Serialize)]
struct InfoResponse {
    service: String,
    version: String,
    model_version: String,
    rules_version: &'static str,
}

/// Recent decisions by transfer, so a retried call gets the same answer. Bounded: once full,
/// the oldest decision is forgotten. Payment-service retries within seconds, so the bound only
/// has to cover a few minutes of traffic; without it the map grew with every transfer ever
/// scored.
#[derive(Debug)]
struct Decisions {
    capacity: usize,
    order: VecDeque<String>,
    by_transfer: HashMap<String, fraud::ScoreTransferResponse>,
}

impl Decisions {
    fn new(capacity: usize) -> Self {
        let capacity = capacity.max(1);
        Self {
            capacity,
            order: VecDeque::with_capacity(capacity.min(4_096)),
            by_transfer: HashMap::with_capacity(capacity.min(4_096)),
        }
    }

    fn get(&self, transfer_id: &str) -> Option<&fraud::ScoreTransferResponse> {
        self.by_transfer.get(transfer_id)
    }

    fn insert(&mut self, transfer_id: String, decision: fraud::ScoreTransferResponse) {
        if self.by_transfer.contains_key(&transfer_id) {
            return;
        }
        while self.order.len() >= self.capacity {
            if let Some(oldest) = self.order.pop_front() {
                self.by_transfer.remove(&oldest);
            }
        }
        self.order.push_back(transfer_id.clone());
        self.by_transfer.insert(transfer_id, decision);
    }

    fn len(&self) -> usize {
        self.by_transfer.len()
    }
}

#[derive(Debug)]
struct Memory {
    decisions: Decisions,
    history: History,
}

/// Shared state: build info, the model, and a readiness flag flipped during start-up and
/// shutdown.
#[derive(Clone, Debug)]
pub struct AppState {
    info: Info,
    ready: Arc<AtomicBool>,
    model: FraudModel,
    memory: Arc<Mutex<Memory>>,
}

impl AppState {
    #[must_use]
    pub fn new(info: Info, model: FraudModel) -> Self {
        Self::with_decision_cache(info, model, DEFAULT_DECISION_CACHE_SIZE)
    }

    /// Like [`AppState::new`], remembering at most `decisions` recent decisions (at least one).
    #[must_use]
    pub fn with_decision_cache(info: Info, model: FraudModel, decisions: usize) -> Self {
        Self {
            info,
            ready: Arc::new(AtomicBool::new(false)),
            model,
            memory: Arc::new(Mutex::new(Memory {
                decisions: Decisions::new(decisions),
                history: History::default(),
            })),
        }
    }

    pub fn set_ready(&self, ready: bool) {
        self.ready.store(ready, Ordering::SeqCst);
    }

    #[must_use]
    pub fn is_ready(&self) -> bool {
        self.ready.load(Ordering::SeqCst)
    }
}

/// The service's own metrics, recorded alongside the spans.
#[derive(Clone)]
struct Metrics {
    duration: Histogram<f64>,
    decisions: Counter<u64>,
}

impl Metrics {
    fn new() -> Self {
        let meter = opentelemetry::global::meter("fraud-service");
        Self {
            duration: meter
                .f64_histogram("rpc.server.call.duration")
                .with_unit("s")
                .with_description("Time to answer a gRPC call")
                .with_boundaries(vec![
                    0.000_5, 0.001, 0.002_5, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0,
                ])
                .build(),
            decisions: meter
                .u64_counter("fraud.decisions")
                .with_description("Transfers scored, by decision")
                .build(),
        }
    }
}

const RPC_SERVICE: &str = "polyglotbank.fraud.v1.FraudService";

#[derive(Clone)]
pub struct FraudGrpcService {
    model: FraudModel,
    memory: Arc<Mutex<Memory>>,
    metrics: Metrics,
}

impl From<&AppState> for FraudGrpcService {
    fn from(state: &AppState) -> Self {
        Self {
            model: state.model.clone(),
            memory: Arc::clone(&state.memory),
            metrics: Metrics::new(),
        }
    }
}

#[tonic::async_trait]
impl fraud::fraud_service_server::FraudService for FraudGrpcService {
    async fn score_transfer(
        &self,
        request: Request<fraud::ScoreTransferRequest>,
    ) -> Result<GrpcResponse<fraud::ScoreTransferResponse>, GrpcStatus> {
        let started = Instant::now();
        let span = tracing::info_span!(
            "polyglotbank.fraud.v1.FraudService/ScoreTransfer",
            otel.kind = "server",
            rpc.system = "grpc",
            rpc.service = RPC_SERVICE,
            rpc.method = "ScoreTransfer",
            rpc.grpc.status_code = Empty,
            otel.status_code = Empty,
            fraud.decision = Empty,
            fraud.model_version = Empty,
            fraud.cached = Empty,
            trace_id = Empty,
            span_id = Empty,
        );
        // The payment service's trace continues here; a call without one starts a new trace.
        let _ = span.set_parent(telemetry::parent_context(request.metadata()));
        // Log lines inside the span carry its ids, so a warning can be found from its trace.
        let ids = span.context().span().span_context().clone();
        if ids.is_valid() {
            span.record("trace_id", tracing::field::display(ids.trace_id()));
            span.record("span_id", tracing::field::display(ids.span_id()));
        }
        let input = request.into_inner();
        let result = span.in_scope(|| self.decide(&input));
        let code = match &result {
            Ok((decision, cached)) => {
                span.record("fraud.decision", decision_name(decision.decision));
                span.record("fraud.model_version", decision.model_version.as_str());
                span.record("fraud.cached", *cached);
                if !cached {
                    self.metrics.decisions.add(
                        1,
                        &[
                            KeyValue::new("fraud.decision", decision_name(decision.decision)),
                            KeyValue::new("fraud.model_version", decision.model_version.clone()),
                        ],
                    );
                }
                tonic::Code::Ok
            }
            Err(status) => {
                if status.code() != tonic::Code::InvalidArgument {
                    span.record("otel.status_code", "ERROR");
                }
                status.code()
            }
        };
        span.record("rpc.grpc.status_code", code as i32);
        self.metrics.duration.record(
            started.elapsed().as_secs_f64(),
            &[
                KeyValue::new("rpc.system", "grpc"),
                KeyValue::new("rpc.service", RPC_SERVICE),
                KeyValue::new("rpc.method", "ScoreTransfer"),
                KeyValue::new("rpc.grpc.status_code", i64::from(code as i32)),
            ],
        );
        result.map(|(decision, _)| GrpcResponse::new(decision))
    }
}

/// The decision's name as analysts and dashboards read it.
fn decision_name(decision: i32) -> &'static str {
    match fraud::Decision::try_from(decision) {
        Ok(fraud::Decision::Approve) => "APPROVE",
        Ok(fraud::Decision::Review) => "REVIEW",
        Ok(fraud::Decision::Decline) => "DECLINE",
        _ => "UNSPECIFIED",
    }
}

impl FraudGrpcService {
    /// Scores a transfer, or returns the decision already made for it. The second value says
    /// whether the decision came from the cache.
    ///
    /// Scoring stays under the lock on purpose: velocity and new-payee features must see every
    /// earlier attempt by the customer, including one being scored at the same moment, or a
    /// burst of parallel transfers would each look like the first. The benchmark in
    /// `benches/scoring.rs` keeps the cost of that choice visible.
    fn decide(
        &self,
        input: &fraud::ScoreTransferRequest,
    ) -> Result<(fraud::ScoreTransferResponse, bool), GrpcStatus> {
        let amount = validate_request(input)?;
        let mut memory = self
            .memory
            .lock()
            .map_err(|_| GrpcStatus::internal("scoring cache is unavailable"))?;
        if let Some(decision) = memory.decisions.get(&input.transfer_id) {
            return Ok((decision.clone(), true));
        }
        let submitted_at = submitted_at(&input.submitted_at);
        let currency = input
            .amount
            .as_ref()
            .map(|money| money.currency.clone())
            .unwrap_or_default();
        let facts = memory.history.facts(
            &input.customer_id,
            &input.destination_iban,
            amount,
            &currency,
            submitted_at,
        );
        let decision = score(input, amount, &facts, Some(&self.model));
        memory.history.record(
            &input.customer_id,
            &input.destination_iban,
            amount,
            &currency,
            submitted_at,
            decision.decision == fraud::Decision::Approve as i32,
        );
        memory
            .decisions
            .insert(input.transfer_id.clone(), decision.clone());
        Ok((decision, false))
    }

    /// How many decisions are remembered for retries.
    #[must_use]
    pub fn remembered_decisions(&self) -> usize {
        self.memory
            .lock()
            .map_or(0, |memory| memory.decisions.len())
    }
}

fn submitted_at(value: &str) -> OffsetDateTime {
    OffsetDateTime::parse(value, &Rfc3339).unwrap_or_else(|error| {
        tracing::warn!(%error, "submitted_at is not RFC 3339; scoring with the time of receipt");
        OffsetDateTime::now_utc()
    })
}

/// Checks the request and returns the amount as a number.
fn validate_request(input: &fraud::ScoreTransferRequest) -> Result<f64, GrpcStatus> {
    if uuid::Uuid::parse_str(&input.transfer_id).is_err()
        || uuid::Uuid::parse_str(&input.customer_id).is_err()
        || uuid::Uuid::parse_str(&input.source_account_id).is_err()
    {
        return Err(GrpcStatus::invalid_argument("identifiers must be UUIDs"));
    }
    if input.destination_iban.is_empty() {
        return Err(GrpcStatus::invalid_argument("destination is required"));
    }
    let Some(amount) = input.amount.as_ref() else {
        return Err(GrpcStatus::invalid_argument("amount is required"));
    };
    if !matches!(amount.currency.as_str(), "TRY" | "EUR") {
        return Err(GrpcStatus::invalid_argument("unsupported currency"));
    }
    let value = amount
        .amount
        .parse::<f64>()
        .map_err(|_| GrpcStatus::invalid_argument("amount must be a decimal"))?;
    if !value.is_finite() || value <= 0.0 {
        return Err(GrpcStatus::invalid_argument("amount must be positive"));
    }
    Ok(value)
}

/// The deterministic rules: amount bands and a missing device fingerprint.
#[must_use]
pub fn rules(amount: f64, device_hash: &str) -> (f64, Vec<String>) {
    let mut score: f64 = 0.02;
    let mut reasons = Vec::new();
    if amount >= 100_000.0 {
        score += 0.8;
        reasons.push("VERY_HIGH_AMOUNT".to_owned());
    } else if amount >= 10_000.0 {
        score += 0.45;
        reasons.push("HIGH_AMOUNT".to_owned());
    }
    if device_hash.is_empty() {
        score += 0.2;
        reasons.push("MISSING_DEVICE_HASH".to_owned());
    }
    (score, reasons)
}

/// Reasons an analyst can read when the model drove the score.
fn model_reasons(facts: &TransferFacts) -> Vec<String> {
    let mut reasons = vec!["MODEL_HIGH_RISK".to_owned()];
    if facts.transfers_last_hour >= 3 {
        reasons.push("VELOCITY_1H".to_owned());
    }
    let well_above_usual = facts
        .typical_amount
        .is_some_and(|typical| facts.amount >= 3.0 * typical);
    if facts.new_payee && (well_above_usual || facts.amount >= 5_000.0) {
        reasons.push("NEW_PAYEE_HIGH_AMOUNT".to_owned());
    }
    reasons
}

/// Combines the rules and the model: the higher score decides.
fn score(
    input: &fraud::ScoreTransferRequest,
    amount: f64,
    facts: &TransferFacts,
    model: Option<&FraudModel>,
) -> fraud::ScoreTransferResponse {
    let (rules_score, mut reasons) = rules(amount, &input.device_hash);
    let mut score = rules_score;
    let mut model_version = RULES_ONLY.to_owned();
    if let Some(model) = model {
        match model.probability(&features(facts)) {
            Ok(probability) => {
                model.version().clone_into(&mut model_version);
                if probability >= REVIEW_THRESHOLD {
                    reasons.extend(model_reasons(facts));
                }
                score = score.max(probability);
            }
            Err(error) => tracing::warn!(%error, "model unavailable; the rules decide alone"),
        }
    }
    let score = score.min(1.0);
    let decision = if score >= DECLINE_THRESHOLD {
        fraud::Decision::Decline
    } else if score >= REVIEW_THRESHOLD {
        fraud::Decision::Review
    } else {
        fraud::Decision::Approve
    };
    fraud::ScoreTransferResponse {
        transfer_id: input.transfer_id.clone(),
        decision: decision as i32,
        score,
        reason_codes: reasons,
        model_version,
        rules_version: RULES_VERSION.to_owned(),
    }
}

#[derive(Serialize)]
struct Status {
    status: &'static str,
}

/// Builds the HTTP router with every route and the security-header layer.
pub fn router(state: AppState) -> Router {
    Router::new()
        .route("/health/live", get(live))
        .route("/health/ready", get(ready))
        .route("/info", get(info))
        .fallback(not_found)
        .layer(middleware::map_response(security_headers))
        .with_state(state)
}

async fn live() -> Json<Status> {
    Json(Status { status: "UP" })
}

async fn ready(State(state): State<AppState>) -> (StatusCode, Json<Status>) {
    if state.is_ready() {
        (StatusCode::OK, Json(Status { status: "UP" }))
    } else {
        (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(Status { status: "DOWN" }),
        )
    }
}

async fn info(State(state): State<AppState>) -> Json<InfoResponse> {
    Json(InfoResponse {
        service: state.info.service.clone(),
        version: state.info.version.clone(),
        model_version: state.model.version().to_owned(),
        rules_version: RULES_VERSION,
    })
}

async fn not_found() -> Response {
    let body = serde_json::json!({
        "type": "about:blank",
        "title": "Not Found",
        "status": 404,
        "detail": "No route matches this request."
    });
    let mut response = (StatusCode::NOT_FOUND, Json(body)).into_response();
    response.headers_mut().insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("application/problem+json"),
    );
    response
}

async fn security_headers(mut response: Response) -> Response {
    let headers = response.headers_mut();
    headers.insert(
        header::X_CONTENT_TYPE_OPTIONS,
        HeaderValue::from_static("nosniff"),
    );
    headers.insert(header::X_FRAME_OPTIONS, HeaderValue::from_static("DENY"));
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    headers.insert(
        header::CONTENT_SECURITY_POLICY,
        HeaderValue::from_static("default-src 'none'; frame-ancestors 'none'"),
    );
    response
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::body::Body;
    use axum::http::Request;
    use http_body_util::BodyExt;
    use tower::ServiceExt;

    fn state() -> AppState {
        let model = match FraudModel::embedded() {
            Ok(model) => model,
            Err(error) => panic!("the embedded model must load: {error}"),
        };
        AppState::new(
            Info {
                service: "fraud-service".into(),
                version: "test".into(),
            },
            model,
        )
    }

    const CUSTOMER: &str = "22222222-2222-4222-8222-222222222222";

    fn request(
        transfer: u32,
        amount: &str,
        iban: &str,
        submitted_at: &str,
    ) -> fraud::ScoreTransferRequest {
        fraud::ScoreTransferRequest {
            transfer_id: format!("11111111-1111-4111-8111-{transfer:012}"),
            customer_id: CUSTOMER.into(),
            source_account_id: "33333333-3333-4333-8333-333333333333".into(),
            destination_iban: iban.into(),
            amount: Some(fraud::Money {
                amount: amount.into(),
                currency: "TRY".into(),
            }),
            submitted_at: submitted_at.into(),
            device_hash: String::new(),
        }
    }

    async fn decide(
        service: &FraudGrpcService,
        input: fraud::ScoreTransferRequest,
    ) -> Result<fraud::ScoreTransferResponse, GrpcStatus> {
        fraud::fraud_service_server::FraudService::score_transfer(
            service,
            tonic::Request::new(input),
        )
        .await
        .map(tonic::Response::into_inner)
    }

    async fn call(app: Router, path: &str) -> Response {
        app.oneshot(
            Request::builder()
                .uri(path)
                .body(Body::empty())
                .unwrap_or_default(),
        )
        .await
        .unwrap_or_else(|err| match err {})
    }

    #[tokio::test]
    async fn liveness_is_up() {
        let res = call(router(state()), "/health/live").await;
        assert_eq!(res.status(), StatusCode::OK);
    }

    #[tokio::test]
    async fn readiness_follows_flag() {
        let state = state();
        let res = call(router(state.clone()), "/health/ready").await;
        assert_eq!(res.status(), StatusCode::SERVICE_UNAVAILABLE);

        state.set_ready(true);
        let res = call(router(state), "/health/ready").await;
        assert_eq!(res.status(), StatusCode::OK);
    }

    #[tokio::test]
    async fn info_returns_build() {
        let res = call(router(state()), "/info").await;
        let bytes = res
            .into_body()
            .collect()
            .await
            .map(http_body_util::Collected::to_bytes)
            .unwrap_or_default();
        let json: serde_json::Value = serde_json::from_slice(&bytes).unwrap_or_default();
        assert_eq!(json["service"], "fraud-service");
        assert_eq!(json["version"], "test");
        assert_eq!(json["model_version"], "fraud-v1");
        assert_eq!(json["rules_version"], "1");
    }

    #[tokio::test]
    async fn unknown_route_is_problem_json_with_security_headers() {
        let res = call(router(state()), "/v1/nope").await;
        assert_eq!(res.status(), StatusCode::NOT_FOUND);
        assert_eq!(
            res.headers()[header::CONTENT_TYPE],
            "application/problem+json"
        );
        assert_eq!(res.headers()[header::X_CONTENT_TYPE_OPTIONS], "nosniff");
        assert_eq!(res.headers()[header::CACHE_CONTROL], "no-store");
    }

    #[tokio::test]
    async fn grpc_scoring_is_idempotent_for_a_transfer() {
        let service = FraudGrpcService::from(&state());
        let input = |amount: &str| fraud::ScoreTransferRequest {
            transfer_id: "11111111-1111-4111-8111-111111111111".into(),
            customer_id: "22222222-2222-4222-8222-222222222222".into(),
            source_account_id: "33333333-3333-4333-8333-333333333333".into(),
            destination_iban: "TR970099900000001000000001".into(),
            amount: Some(fraud::Money {
                amount: amount.into(),
                currency: "TRY".into(),
            }),
            submitted_at: "2026-12-13T00:00:00Z".into(),
            device_hash: "opaque-hash".into(),
        };
        let first = fraud::fraud_service_server::FraudService::score_transfer(
            &service,
            tonic::Request::new(input("1000.0000")),
        )
        .await;
        let repeated = fraud::fraud_service_server::FraudService::score_transfer(
            &service,
            tonic::Request::new(input("100000.0000")),
        )
        .await;
        match (first, repeated) {
            (Ok(first), Ok(repeated)) => assert_eq!(first.into_inner(), repeated.into_inner()),
            (Err(error), _) | (_, Err(error)) => {
                panic!("valid scoring request unexpectedly failed: {error}")
            }
        }
    }

    #[tokio::test]
    async fn very_large_transfer_is_declined() {
        let service = FraudGrpcService::from(&state());
        let result = fraud::fraud_service_server::FraudService::score_transfer(
            &service,
            tonic::Request::new(fraud::ScoreTransferRequest {
                transfer_id: "11111111-1111-4111-8111-111111111111".into(),
                customer_id: "22222222-2222-4222-8222-222222222222".into(),
                source_account_id: "33333333-3333-4333-8333-333333333333".into(),
                destination_iban: "TR970099900000001000000001".into(),
                amount: Some(fraud::Money {
                    amount: "100000.0000".into(),
                    currency: "TRY".into(),
                }),
                submitted_at: "2026-12-13T00:00:00Z".into(),
                device_hash: "opaque-hash".into(),
            }),
        )
        .await;
        match result {
            Ok(response) => assert_eq!(
                response.into_inner().decision,
                fraud::Decision::Decline as i32
            ),
            Err(error) => panic!("valid scoring request unexpectedly failed: {error}"),
        }
    }

    #[tokio::test]
    async fn an_everyday_first_transfer_is_approved_by_rules_and_model() {
        let service = FraudGrpcService::from(&state());
        let night = "2026-12-16T01:30:00Z";
        match decide(&service, request(1, "20.0000", "TR01", night)).await {
            Ok(decision) => {
                assert_eq!(decision.decision, fraud::Decision::Approve as i32);
                assert_eq!(decision.model_version, "fraud-v1");
                assert_eq!(decision.rules_version, "1");
                assert_eq!(decision.reason_codes, vec!["MISSING_DEVICE_HASH"]);
                assert!((decision.score - 0.22).abs() < 1e-9);
            }
            Err(error) => panic!("valid scoring request unexpectedly failed: {error}"),
        }
    }

    #[tokio::test]
    async fn a_burst_to_new_payees_far_above_usual_is_declined_by_the_model() {
        let service = FraudGrpcService::from(&state());
        for (n, minute) in (0..3).zip(["00", "05", "10"]) {
            let at = format!("2026-12-16T02:{minute}:00Z");
            let small = decide(&service, request(n, "250.0000", &format!("TR0{n}"), &at)).await;
            assert!(small.is_ok_and(|d| d.decision == fraud::Decision::Approve as i32));
        }
        let burst = decide(
            &service,
            request(9, "9000.0000", "TR99", "2026-12-16T02:20:00Z"),
        )
        .await;
        match burst {
            Ok(decision) => {
                assert_eq!(decision.decision, fraud::Decision::Decline as i32);
                assert!(decision.score >= DECLINE_THRESHOLD);
                for reason in ["MODEL_HIGH_RISK", "VELOCITY_1H", "NEW_PAYEE_HIGH_AMOUNT"] {
                    assert!(
                        decision.reason_codes.iter().any(|r| r == reason),
                        "{reason}"
                    );
                }
            }
            Err(error) => panic!("valid scoring request unexpectedly failed: {error}"),
        }
    }

    #[test]
    fn without_the_model_the_rules_decide_alone() {
        let input = request(1, "15000.0000", "TR01", "2026-12-16T10:00:00Z");
        let facts = History::default().facts(
            CUSTOMER,
            "TR01",
            15_000.0,
            "TRY",
            OffsetDateTime::UNIX_EPOCH,
        );
        let decision = score(&input, 15_000.0, &facts, None);
        assert_eq!(decision.model_version, RULES_ONLY);
        assert_eq!(decision.decision, fraud::Decision::Review as i32);
        assert_eq!(
            decision.reason_codes,
            vec!["HIGH_AMOUNT", "MISSING_DEVICE_HASH"]
        );
    }

    /// Only an approved transfer teaches the history a payee: a declined attempt to the same
    /// IBAN must leave it new, or a fraudster could warm a payee up with blocked transfers.
    #[tokio::test]
    async fn only_approved_transfers_make_a_payee_known() {
        let service = FraudGrpcService::from(&state());
        let known = "TR330006100519786457841326";
        let tried = "TR860006100519786457849999";
        let approved = decide(&service, request(1, "50.00", known, "2026-12-18T10:00:00Z")).await;
        assert!(
            matches!(&approved, Ok(r) if r.decision == fraud::Decision::Approve as i32),
            "{approved:?}"
        );
        let declined = decide(
            &service,
            request(2, "250000.00", tried, "2026-12-18T10:01:00Z"),
        )
        .await;
        assert!(
            matches!(&declined, Ok(r) if r.decision == fraud::Decision::Decline as i32),
            "{declined:?}"
        );

        let at = time::macros::datetime!(2026-12-18 10:02 UTC);
        let memory = service.memory.lock();
        assert!(memory.is_ok(), "the memory lock is not poisoned");
        if let Ok(memory) = memory {
            assert!(
                !memory
                    .history
                    .facts(CUSTOMER, known, 50.0, "TRY", at)
                    .new_payee
            );
            assert!(
                memory
                    .history
                    .facts(CUSTOMER, tried, 50.0, "TRY", at)
                    .new_payee
            );
        }
    }

    #[test]
    fn model_reasons_name_what_stood_out() {
        let facts = TransferFacts {
            amount: 100.0,
            currency: "TRY".into(),
            utc_hour: 3.0,
            new_payee: true,
            transfers_last_hour: 0,
            typical_amount: Some(90.0),
        };
        assert_eq!(model_reasons(&facts), vec!["MODEL_HIGH_RISK"]);
        let large = TransferFacts {
            amount: 6_000.0,
            typical_amount: None,
            ..facts
        };
        assert_eq!(
            model_reasons(&large),
            vec!["MODEL_HIGH_RISK", "NEW_PAYEE_HIGH_AMOUNT"]
        );
    }

    #[test]
    fn an_unreadable_submission_time_falls_back_to_now() {
        let before = OffsetDateTime::now_utc();
        assert!(submitted_at("yesterday") >= before);
        assert_eq!(
            submitted_at("2026-12-16T10:00:00+03:00"),
            time::macros::datetime!(2026-12-16 07:00:00 UTC)
        );
    }

    #[tokio::test]
    async fn invalid_requests_are_rejected() {
        let service = FraudGrpcService::from(&state());
        let valid = || request(1, "10.0000", "TR01", "2026-12-16T10:00:00Z");
        let cases = [
            fraud::ScoreTransferRequest {
                transfer_id: "nope".into(),
                ..valid()
            },
            fraud::ScoreTransferRequest {
                destination_iban: String::new(),
                ..valid()
            },
            fraud::ScoreTransferRequest {
                amount: None,
                ..valid()
            },
            fraud::ScoreTransferRequest {
                amount: Some(fraud::Money {
                    amount: "10".into(),
                    currency: "USD".into(),
                }),
                ..valid()
            },
            fraud::ScoreTransferRequest {
                amount: Some(fraud::Money {
                    amount: "ten".into(),
                    currency: "TRY".into(),
                }),
                ..valid()
            },
            fraud::ScoreTransferRequest {
                amount: Some(fraud::Money {
                    amount: "-1".into(),
                    currency: "TRY".into(),
                }),
                ..valid()
            },
        ];
        for case in cases {
            let error = decide(&service, case).await.err();
            assert_eq!(error.map(|e| e.code()), Some(tonic::Code::InvalidArgument));
        }
    }

    #[test]
    fn the_decision_cache_forgets_the_oldest_once_full() {
        let decision = |id: &str| fraud::ScoreTransferResponse {
            transfer_id: id.into(),
            ..fraud::ScoreTransferResponse::default()
        };
        let mut decisions = Decisions::new(2);
        decisions.insert("a".into(), decision("a"));
        decisions.insert("b".into(), decision("b"));
        decisions.insert("a".into(), decision("a-again"));
        assert_eq!(
            decisions.get("a").map(|d| d.transfer_id.as_str()),
            Some("a")
        );
        decisions.insert("c".into(), decision("c"));
        assert!(decisions.get("a").is_none());
        assert!(decisions.get("b").is_some() && decisions.get("c").is_some());
        assert_eq!(decisions.len(), 2);
        assert_eq!(Decisions::new(0).capacity, 1);
    }

    #[tokio::test]
    async fn the_service_remembers_at_most_the_configured_decisions() {
        let model = FraudModel::embedded().unwrap_or_else(|error| panic!("model: {error}"));
        let state = AppState::with_decision_cache(
            Info {
                service: "fraud-service".into(),
                version: "test".into(),
            },
            model,
            3,
        );
        let service = FraudGrpcService::from(&state);
        for transfer in 1..=5 {
            let input = request(
                transfer,
                "100",
                "TR970099900000001000000001",
                "2026-12-13T10:00:00Z",
            );
            assert!(decide(&service, input).await.is_ok());
        }
        assert_eq!(service.remembered_decisions(), 3);
    }

    #[test]
    fn decisions_have_readable_names() {
        assert_eq!(decision_name(fraud::Decision::Approve as i32), "APPROVE");
        assert_eq!(decision_name(fraud::Decision::Review as i32), "REVIEW");
        assert_eq!(decision_name(fraud::Decision::Decline as i32), "DECLINE");
        assert_eq!(decision_name(99), "UNSPECIFIED");
    }
}
