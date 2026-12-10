//! Fraud service: scores every transfer before money is reserved.
//!
//! Phase 1 ships the HTTP shell (health and info). The gRPC scoring API, the
//! rules engine and ONNX inference arrive in Phase 3 behind the same router.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

use axum::extract::State;
use axum::http::{HeaderValue, StatusCode, header};
use axum::response::{IntoResponse, Response};
use axum::routing::get;
use axum::{Json, Router, middleware};
use serde::Serialize;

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
}

impl AppState {
    #[must_use]
    pub fn new(info: Info) -> Self {
        Self {
            info,
            ready: Arc::new(AtomicBool::new(false)),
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
}
