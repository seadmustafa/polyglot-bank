//! Log lines carry the trace they belong to, also when no span is exported. This lives in its own
//! test binary because it installs a scoped `tracing` subscriber, which other tests running in
//! parallel in the same process would race with through `tracing`'s global callsite cache.

use std::io::Write;
use std::sync::{Arc, Mutex};

use fraud_service::fraud::fraud_service_server::FraudService;
use fraud_service::model::FraudModel;
use fraud_service::{AppState, FraudGrpcService, Info, fraud, telemetry};
use opentelemetry_sdk::trace::SdkTracerProvider;
use serde_json::Value;

const CALLER_TRACE: &str = "4bf92f3577b34da6a3ce929d0e0e4736";
const CALLER_SPAN: &str = "00f067aa0ba902b7";

/// Collects what the log layer writes.
#[derive(Clone, Default)]
struct Captured(Arc<Mutex<Vec<u8>>>);

impl Write for Captured {
    fn write(&mut self, bytes: &[u8]) -> std::io::Result<usize> {
        self.0
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .extend_from_slice(bytes);
        Ok(bytes.len())
    }

    fn flush(&mut self) -> std::io::Result<()> {
        Ok(())
    }
}

impl Captured {
    fn lines(&self) -> Vec<Value> {
        let bytes = self
            .0
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .clone();
        String::from_utf8_lossy(&bytes)
            .lines()
            .map(|line| serde_json::from_str(line).unwrap_or_else(|e| panic!("{e}: {line}")))
            .collect()
    }
}

/// A call whose submission time cannot be read, so scoring logs one warning inside its span.
/// Each call needs its own transfer: a repeated one is answered from the decision cache.
fn call(transfer: u32, traceparent: Option<&str>) -> tonic::Request<fraud::ScoreTransferRequest> {
    let mut call = tonic::Request::new(fraud::ScoreTransferRequest {
        transfer_id: format!("11111111-1111-4111-8111-{transfer:012}"),
        customer_id: "22222222-2222-4222-8222-222222222222".into(),
        source_account_id: "33333333-3333-4333-8333-333333333333".into(),
        destination_iban: "TR970099900000001000000001".into(),
        amount: Some(fraud::Money {
            amount: "100".into(),
            currency: "TRY".into(),
        }),
        submitted_at: "yesterday".into(),
        device_hash: "d1".into(),
    });
    if let Some(value) = traceparent {
        call.metadata_mut().insert(
            "traceparent",
            value.parse().unwrap_or_else(|_| unreachable!()),
        );
    }
    call
}

fn service() -> FraudGrpcService {
    let model = FraudModel::embedded().unwrap_or_else(|error| panic!("model: {error}"));
    FraudGrpcService::from(&AppState::new(
        Info {
            service: "fraud-service".into(),
            version: "test".into(),
        },
        model,
    ))
}

fn ids(line: &Value) -> (String, String) {
    let field = |name: &str| {
        line["span"][name]
            .as_str()
            .unwrap_or_else(|| panic!("no span.{name} in {line}"))
            .to_owned()
    };
    (field("trace_id"), field("span_id"))
}

#[tokio::test]
async fn warnings_carry_the_trace_even_when_no_span_is_exported() {
    telemetry::install_propagator();
    // No exporter: the same provider the service builds when OTLP export is off.
    let provider = SdkTracerProvider::builder().build();
    let logs = Captured::default();
    let writer = logs.clone();
    let guard =
        tracing::subscriber::set_default(telemetry::subscriber(move || writer.clone(), &provider));

    let service = service();
    let traceparent = format!("00-{CALLER_TRACE}-{CALLER_SPAN}-01");
    assert!(
        service
            .score_transfer(call(1, Some(&traceparent)))
            .await
            .is_ok()
    );
    assert!(service.score_transfer(call(2, None)).await.is_ok());
    drop(guard);

    let warnings: Vec<Value> = logs
        .lines()
        .into_iter()
        .filter(|line| line["level"] == "WARN")
        .collect();
    assert_eq!(warnings.len(), 2, "one warning per call: {warnings:?}");

    // Within the caller's trace, under a span of its own.
    let (trace, span) = ids(&warnings[0]);
    assert_eq!(trace, CALLER_TRACE);
    assert_eq!(span.len(), 16);
    assert_ne!(span, CALLER_SPAN);

    // A call with no trace context starts one, and its log line says which.
    let (trace, span) = ids(&warnings[1]);
    assert_eq!(trace.len(), 32);
    assert_ne!(trace, CALLER_TRACE);
    assert_ne!(trace, "0".repeat(32));
    assert_eq!(span.len(), 16);
}
