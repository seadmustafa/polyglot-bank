//! Fraud service: scores every transfer before money is reserved.
//!
//! Health and build information use HTTP; transfer decisions use the gRPC contract.
//! Each transfer gets the higher of two scores: the deterministic rules and the ONNX model
//! trained in `ml/fraud-model` (ADR 0012).

pub mod features;
pub mod model;

use std::collections::HashMap;
use std::sync::Arc;
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, Ordering};

use axum::extract::State;
use axum::http::{HeaderValue, StatusCode, header};
use axum::response::{IntoResponse, Response};
use axum::routing::get;
use axum::{Json, Router, middleware};
use serde::Serialize;
use time::OffsetDateTime;
use time::format_description::well_known::Rfc3339;
use tonic::{Request, Response as GrpcResponse, Status as GrpcStatus};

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

#[derive(Debug, Default)]
struct Memory {
    decisions: HashMap<String, fraud::ScoreTransferResponse>,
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
        Self {
            info,
            ready: Arc::new(AtomicBool::new(false)),
            model,
            memory: Arc::new(Mutex::new(Memory::default())),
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

#[derive(Clone)]
pub struct FraudGrpcService {
    model: FraudModel,
    memory: Arc<Mutex<Memory>>,
}

impl From<&AppState> for FraudGrpcService {
    fn from(state: &AppState) -> Self {
        Self {
            model: state.model.clone(),
            memory: Arc::clone(&state.memory),
        }
    }
}

#[tonic::async_trait]
impl fraud::fraud_service_server::FraudService for FraudGrpcService {
    async fn score_transfer(
        &self,
        request: Request<fraud::ScoreTransferRequest>,
    ) -> Result<GrpcResponse<fraud::ScoreTransferResponse>, GrpcStatus> {
        let input = request.into_inner();
        let amount = validate_request(&input)?;
        let mut memory = self
            .memory
            .lock()
            .map_err(|_| GrpcStatus::internal("scoring cache is unavailable"))?;
        if let Some(decision) = memory.decisions.get(&input.transfer_id) {
            return Ok(GrpcResponse::new(decision.clone()));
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
        let decision = score(&input, amount, &facts, Some(&self.model));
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
        Ok(GrpcResponse::new(decision))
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
}
