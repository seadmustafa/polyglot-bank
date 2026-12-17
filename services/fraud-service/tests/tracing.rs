//! The gRPC handler continues the caller's trace. This lives in its own test binary because
//! it installs a scoped `tracing` subscriber, which other tests running in parallel in the same
//! process would race with through `tracing`'s global callsite cache.

use fraud_service::fraud::fraud_service_server::FraudService;
use fraud_service::model::FraudModel;
use fraud_service::{AppState, FraudGrpcService, Info, fraud, telemetry};
use opentelemetry::trace::{SpanKind, Status, TracerProvider as _};
use opentelemetry_sdk::trace::{InMemorySpanExporter, SdkTracerProvider, SpanData};
use tracing_subscriber::layer::SubscriberExt;

fn request(customer: &str) -> fraud::ScoreTransferRequest {
    fraud::ScoreTransferRequest {
        transfer_id: "11111111-1111-4111-8111-000000000007".into(),
        customer_id: customer.into(),
        source_account_id: "33333333-3333-4333-8333-333333333333".into(),
        destination_iban: "TR970099900000001000000001".into(),
        amount: Some(fraud::Money {
            amount: "100".into(),
            currency: "TRY".into(),
        }),
        submitted_at: "2026-12-13T10:00:00Z".into(),
        device_hash: "d1".into(),
    }
}

fn attribute(span: &SpanData, key: &str) -> Option<String> {
    span.attributes
        .iter()
        .find(|kv| kv.key.as_str() == key)
        .map(|kv| kv.value.to_string())
}

#[tokio::test]
async fn scoring_continues_the_callers_trace() {
    telemetry::install_propagator();
    let exporter = InMemorySpanExporter::default();
    let provider = SdkTracerProvider::builder()
        .with_simple_exporter(exporter.clone())
        .build();
    let subscriber = tracing_subscriber::registry()
        .with(tracing_opentelemetry::layer().with_tracer(provider.tracer("test")));
    let guard = tracing::subscriber::set_default(subscriber);

    let model = FraudModel::embedded().unwrap_or_else(|error| panic!("model: {error}"));
    let state = AppState::new(
        Info {
            service: "fraud-service".into(),
            version: "test".into(),
        },
        model,
    );
    let service = FraudGrpcService::from(&state);
    let mut call = tonic::Request::new(request("22222222-2222-4222-8222-222222222222"));
    call.metadata_mut().insert(
        "traceparent",
        "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
            .parse()
            .unwrap_or_else(|_| unreachable!()),
    );
    assert!(service.score_transfer(call).await.is_ok());
    let rejected = service
        .score_transfer(tonic::Request::new(request("not-a-uuid")))
        .await;
    assert_eq!(
        rejected.err().map(|status| status.code()),
        Some(tonic::Code::InvalidArgument)
    );
    drop(guard);
    assert!(provider.force_flush().is_ok());

    let spans = exporter.get_finished_spans().unwrap_or_default();
    assert_eq!(spans.len(), 2, "one server span per call");
    let traced = &spans[0];
    assert_eq!(
        traced.name,
        "polyglotbank.fraud.v1.FraudService/ScoreTransfer"
    );
    assert_eq!(traced.span_kind, SpanKind::Server);
    assert_eq!(
        traced.span_context.trace_id().to_string(),
        "4bf92f3577b34da6a3ce929d0e0e4736"
    );
    assert_eq!(traced.parent_span_id.to_string(), "00f067aa0ba902b7");
    assert_eq!(
        attribute(traced, "fraud.decision").as_deref(),
        Some("APPROVE")
    );
    assert_eq!(attribute(traced, "fraud.cached").as_deref(), Some("false"));
    assert_eq!(
        attribute(traced, "rpc.grpc.status_code").as_deref(),
        Some("0")
    );

    // A rejected request is the caller's mistake, not a server error, and has no parent.
    let rejected = &spans[1];
    assert_eq!(
        attribute(rejected, "rpc.grpc.status_code").as_deref(),
        Some("3")
    );
    assert_eq!(rejected.status, Status::Unset);
    assert_ne!(
        rejected.span_context.trace_id(),
        traced.span_context.trace_id()
    );
}
