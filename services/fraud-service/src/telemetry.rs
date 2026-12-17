//! OpenTelemetry for the fraud service (ADR 0013).
//!
//! Logs stay JSON on stdout. When `OTEL_EXPORTER_OTLP_ENDPOINT` is set, spans and metrics also
//! go to that collector over OTLP/HTTP; without it, or with `OTEL_SDK_DISABLED=true`, spans are
//! still made but go nowhere, so the service keeps reading the W3C `traceparent` it is sent and
//! its logs carry the caller's `trace_id` either way.

use std::time::Duration;

use opentelemetry::propagation::{Extractor, TextMapCompositePropagator};
use opentelemetry::trace::TracerProvider as _;
use opentelemetry::{KeyValue, global};
use opentelemetry_otlp::{MetricExporter, SpanExporter};
use opentelemetry_sdk::Resource;
use opentelemetry_sdk::metrics::{PeriodicReader, SdkMeterProvider};
use opentelemetry_sdk::propagation::{BaggagePropagator, TraceContextPropagator};
use opentelemetry_sdk::trace::SdkTracerProvider;
use tonic::metadata::{KeyRef, MetadataMap};
use tracing_subscriber::fmt::MakeWriter;
use tracing_subscriber::layer::SubscriberExt;
use tracing_subscriber::util::SubscriberInitExt;
use tracing_subscriber::{EnvFilter, Layer};

/// How often metrics are pushed to the collector.
const METRIC_INTERVAL: Duration = Duration::from_secs(15);

/// Whether spans and metrics should be exported, read from the standard OpenTelemetry variables.
#[must_use]
pub fn enabled(var: impl Fn(&str) -> Option<String>) -> bool {
    if var("OTEL_SDK_DISABLED").is_some_and(|v| v.trim().eq_ignore_ascii_case("true")) {
        return false;
    }
    [
        "OTEL_EXPORTER_OTLP_ENDPOINT",
        "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT",
    ]
    .iter()
    .any(|name| var(name).is_some_and(|v| !v.trim().is_empty()))
}

/// Installs the W3C trace-context and baggage propagator. Safe to call more than once.
pub fn install_propagator() {
    global::set_text_map_propagator(TextMapCompositePropagator::new(vec![
        Box::new(TraceContextPropagator::new()),
        Box::new(BaggagePropagator::new()),
    ]));
}

/// The resource every span and metric is tagged with.
#[must_use]
pub fn resource(service: &str, version: &str) -> Resource {
    Resource::builder()
        .with_service_name(service.to_owned())
        .with_attributes([
            KeyValue::new("service.version", version.to_owned()),
            KeyValue::new("service.namespace", "polyglot-bank"),
        ])
        .build()
}

/// The exporters started by [`init`]; flush them with [`Telemetry::shutdown`] before exit.
#[derive(Debug, Default)]
pub struct Telemetry {
    tracer_provider: Option<SdkTracerProvider>,
    meter_provider: Option<SdkMeterProvider>,
    exporting: bool,
}

impl Telemetry {
    /// Whether spans and metrics are being exported.
    #[must_use]
    pub fn exporting(&self) -> bool {
        self.exporting
    }

    /// Flushes and stops the exporters. Failures are logged, not returned: shutdown goes on.
    pub fn shutdown(self) {
        if let Some(provider) = self.tracer_provider
            && let Err(error) = provider.shutdown()
        {
            tracing::warn!(%error, "span export did not flush");
        }
        if let Some(provider) = self.meter_provider
            && let Err(error) = provider.shutdown()
        {
            tracing::warn!(%error, "metric export did not flush");
        }
    }
}

/// The log and span layers every subscriber of this service has: JSON log lines written to
/// `writer`, and spans made by `tracer_provider`. Both follow `RUST_LOG` (info by default), so
/// library noise stays out of logs and traces alike.
///
/// The span layer is there even when nothing is exported: it gives each request span its ids,
/// which the request span records as `trace_id` and `span_id` for the log lines inside it.
pub fn subscriber<W>(
    writer: W,
    tracer_provider: &SdkTracerProvider,
) -> impl tracing::Subscriber + Send + Sync + 'static
where
    W: for<'w> MakeWriter<'w> + Send + Sync + 'static,
{
    let level = || EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info"));
    let logs = tracing_subscriber::fmt::layer()
        .json()
        .with_writer(writer)
        .with_filter(level());
    let spans = tracing_opentelemetry::layer()
        .with_tracer(tracer_provider.tracer("fraud-service"))
        .with_filter(level());
    tracing_subscriber::registry().with(logs).with(spans)
}

/// Sets up JSON logs, the propagator and, when configured, OTLP export of spans and metrics.
///
/// # Errors
///
/// Fails when the OTLP exporters cannot be built from the environment, for example an
/// endpoint that is not a URL, or when a global subscriber is already installed.
pub fn init(service: &str, version: &str) -> Result<Telemetry, Box<dyn std::error::Error>> {
    install_propagator();
    let resource = resource(service, version);
    if !enabled(|name| std::env::var(name).ok()) {
        // Spans with no exporter: they cost a few ids per request and give the logs their trace.
        let tracer_provider = SdkTracerProvider::builder().with_resource(resource).build();
        subscriber(std::io::stdout, &tracer_provider).try_init()?;
        return Ok(Telemetry {
            tracer_provider: Some(tracer_provider),
            meter_provider: None,
            exporting: false,
        });
    }

    let tracer_provider = SdkTracerProvider::builder()
        .with_batch_exporter(SpanExporter::builder().with_http().build()?)
        .with_resource(resource.clone())
        .build();
    let meter_provider = SdkMeterProvider::builder()
        .with_reader(
            PeriodicReader::builder(MetricExporter::builder().with_http().build()?)
                .with_interval(METRIC_INTERVAL)
                .build(),
        )
        .with_resource(resource)
        .build();
    global::set_tracer_provider(tracer_provider.clone());
    global::set_meter_provider(meter_provider.clone());
    subscriber(std::io::stdout, &tracer_provider).try_init()?;
    Ok(Telemetry {
        tracer_provider: Some(tracer_provider),
        meter_provider: Some(meter_provider),
        exporting: true,
    })
}

/// Reads propagation headers out of gRPC request metadata.
pub struct MetadataExtractor<'a>(pub &'a MetadataMap);

impl Extractor for MetadataExtractor<'_> {
    fn get(&self, key: &str) -> Option<&str> {
        self.0.get(key).and_then(|value| value.to_str().ok())
    }

    fn keys(&self) -> Vec<&str> {
        self.0
            .keys()
            .filter_map(|key| match key {
                KeyRef::Ascii(name) => Some(name.as_str()),
                KeyRef::Binary(_) => None,
            })
            .collect()
    }
}

/// The caller's trace context, taken from gRPC metadata.
#[must_use]
pub fn parent_context(metadata: &MetadataMap) -> opentelemetry::Context {
    global::get_text_map_propagator(|propagator| propagator.extract(&MetadataExtractor(metadata)))
}

#[cfg(test)]
mod tests {
    use super::*;
    use opentelemetry::trace::TraceContextExt;

    fn env(pairs: &[(&str, &str)]) -> impl Fn(&str) -> Option<String> {
        let pairs: Vec<(String, String)> = pairs
            .iter()
            .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
            .collect();
        move |name| {
            pairs
                .iter()
                .find(|(k, _)| k == name)
                .map(|(_, v)| v.clone())
        }
    }

    #[test]
    fn export_needs_an_endpoint_and_can_be_switched_off() {
        assert!(!enabled(env(&[])));
        assert!(!enabled(env(&[("OTEL_EXPORTER_OTLP_ENDPOINT", " ")])));
        assert!(enabled(env(&[(
            "OTEL_EXPORTER_OTLP_ENDPOINT",
            "http://otel-lgtm:4318"
        )])));
        assert!(enabled(env(&[(
            "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT",
            "http://otel-lgtm:4318/v1/traces"
        )])));
        assert!(!enabled(env(&[
            ("OTEL_EXPORTER_OTLP_ENDPOINT", "http://otel-lgtm:4318"),
            ("OTEL_SDK_DISABLED", "TRUE"),
        ])));
    }

    #[test]
    fn the_callers_trace_is_read_from_grpc_metadata() {
        install_propagator();
        let mut metadata = MetadataMap::new();
        metadata.insert(
            "traceparent",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
                .parse()
                .unwrap_or_else(|_| unreachable!()),
        );
        metadata.insert_bin(
            "ignored-bin",
            tonic::metadata::MetadataValue::from_bytes(b"x"),
        );
        assert_eq!(MetadataExtractor(&metadata).keys(), vec!["traceparent"]);
        let cx = parent_context(&metadata);
        let span = cx.span();
        let parent = span.span_context();
        assert!(parent.is_remote());
        assert_eq!(
            parent.trace_id().to_string(),
            "4bf92f3577b34da6a3ce929d0e0e4736"
        );
        assert_eq!(parent.span_id().to_string(), "00f067aa0ba902b7");
    }

    #[test]
    fn no_traceparent_means_no_parent() {
        install_propagator();
        let cx = parent_context(&MetadataMap::new());
        assert!(!cx.span().span_context().is_valid());
    }

    #[test]
    fn the_resource_names_the_service() {
        let resource = resource("fraud-service", "1.2.3");
        let get = |key: &'static str| resource.get(&opentelemetry::Key::from_static_str(key));
        assert_eq!(
            get("service.name").map(|v| v.to_string()),
            Some("fraud-service".to_owned())
        );
        assert_eq!(
            get("service.version").map(|v| v.to_string()),
            Some("1.2.3".to_owned())
        );
        assert_eq!(
            get("service.namespace").map(|v| v.to_string()),
            Some("polyglot-bank".to_owned())
        );
    }

    #[test]
    fn a_disabled_telemetry_shuts_down_quietly() {
        let telemetry = Telemetry::default();
        assert!(!telemetry.exporting());
        telemetry.shutdown();
    }
}
