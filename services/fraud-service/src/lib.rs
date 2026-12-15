//! Fraud service: scores every transfer before money is reserved.
//!
//! Health and build information use HTTP; transfer decisions use the gRPC contract.
//! The deterministic rules scorer remains in place until the ONNX hand-off.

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
use tonic::{Request, Response as GrpcResponse, Status as GrpcStatus};

#[allow(clippy::all, clippy::pedantic)]
pub mod fraud {
    tonic::include_proto!("polyglotbank.fraud.v1");
}

/// Build metadata returned by `/info`.
#[derive(Clone, Debug, Serialize, PartialEq, Eq)]
pub struct Info {
    pub service: String,
    pub version: String,
}

/// Shared state: build info plus a readiness flag flipped during start-up and shutdown.
#[derive(Clone, Debug)]
pub struct AppState {
    info: Info,
    ready: Arc<AtomicBool>,
    decisions: Arc<Mutex<HashMap<String, fraud::ScoreTransferResponse>>>,
}

impl AppState {
    #[must_use]
    pub fn new(info: Info) -> Self {
        Self {
            info,
            ready: Arc::new(AtomicBool::new(false)),
            decisions: Arc::new(Mutex::new(HashMap::new())),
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
    decisions: Arc<Mutex<HashMap<String, fraud::ScoreTransferResponse>>>,
}

impl From<&AppState> for FraudGrpcService {
    fn from(state: &AppState) -> Self {
        Self {
            decisions: Arc::clone(&state.decisions),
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
        validate_request(&input)?;
        let mut decisions = self
            .decisions
            .lock()
            .map_err(|_| GrpcStatus::internal("scoring cache is unavailable"))?;
        if let Some(decision) = decisions.get(&input.transfer_id) {
            return Ok(GrpcResponse::new(decision.clone()));
        }
        let decision = score(&input)?;
        decisions.insert(input.transfer_id, decision.clone());
        Ok(GrpcResponse::new(decision))
    }
}

fn validate_request(input: &fraud::ScoreTransferRequest) -> Result<(), GrpcStatus> {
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
    Ok(())
}

fn score(input: &fraud::ScoreTransferRequest) -> Result<fraud::ScoreTransferResponse, GrpcStatus> {
    let amount = input
        .amount
        .as_ref()
        .ok_or_else(|| GrpcStatus::invalid_argument("amount is required"))?
        .amount
        .parse::<f64>()
        .map_err(|_| GrpcStatus::invalid_argument("amount must be a decimal"))?;
    let mut score: f64 = 0.02;
    let mut reasons = Vec::new();
    if amount >= 100_000.0 {
        score += 0.8;
        reasons.push("VERY_HIGH_AMOUNT".to_owned());
    } else if amount >= 10_000.0 {
        score += 0.45;
        reasons.push("HIGH_AMOUNT".to_owned());
    }
    if input.device_hash.is_empty() {
        score += 0.2;
        reasons.push("MISSING_DEVICE_HASH".to_owned());
    }
    let decision = if score >= 0.8 {
        fraud::Decision::Decline
    } else if score >= 0.4 {
        fraud::Decision::Review
    } else {
        fraud::Decision::Approve
    };
    Ok(fraud::ScoreTransferResponse {
        transfer_id: input.transfer_id.clone(),
        decision: decision as i32,
        score,
        reason_codes: reasons,
        model_version: "rules-only-1".to_owned(),
        rules_version: "1".to_owned(),
    })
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

async fn info(State(state): State<AppState>) -> Json<Info> {
    Json(state.info.clone())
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
        AppState::new(Info {
            service: "fraud-service".into(),
            version: "test".into(),
        })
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
}
