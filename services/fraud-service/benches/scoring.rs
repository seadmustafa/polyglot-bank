//! Scoring latency inside the process: the model alone, a fresh transfer through the gRPC
//! handler, and a retried transfer answered from the decision cache.
//!
//! Run with `cargo bench --bench scoring`. The end-to-end p99 objective over the network is
//! checked by the k6 suite in `tests/perf` (ADR 0014); this bench shows where the time goes
//! and catches regressions in the hot path.

use std::hint::black_box;
use std::sync::atomic::{AtomicU64, Ordering};

use criterion::{Criterion, criterion_group, criterion_main};
use fraud_service::features::{TransferFacts, features};
use fraud_service::fraud::fraud_service_server::FraudService;
use fraud_service::model::FraudModel;
use fraud_service::{AppState, FraudGrpcService, Info, fraud};
use tonic::Request;

fn request(transfer: u64) -> fraud::ScoreTransferRequest {
    fraud::ScoreTransferRequest {
        transfer_id: format!("11111111-1111-4111-8111-{transfer:012}"),
        // A thousand customers, so velocity and payee history look like real traffic.
        customer_id: format!("22222222-2222-4222-8222-{:012}", transfer % 1_000),
        source_account_id: "33333333-3333-4333-8333-333333333333".into(),
        destination_iban: format!("TR9700999000000010000{:05}", transfer % 50),
        amount: Some(fraud::Money {
            amount: format!("{}.50", 100 + transfer % 900),
            currency: "TRY".into(),
        }),
        submitted_at: "2026-12-01T10:15:00Z".into(),
        device_hash: "d1".into(),
    }
}

fn bench(c: &mut Criterion) {
    let model = FraudModel::embedded().unwrap_or_else(|error| panic!("model: {error}"));
    let facts = TransferFacts {
        amount: 2_500.0,
        currency: "TRY".into(),
        utc_hour: 10.25,
        new_payee: true,
        transfers_last_hour: 2,
        typical_amount: Some(400.0),
    };
    let vector = features(&facts);
    c.bench_function("model probability", |b| {
        b.iter(|| model.probability(black_box(&vector)));
    });

    let runtime = tokio::runtime::Builder::new_current_thread()
        .build()
        .unwrap_or_else(|error| panic!("runtime: {error}"));
    let state = AppState::new(
        Info {
            service: "fraud-service".into(),
            version: "bench".into(),
        },
        model,
    );
    let service = FraudGrpcService::from(&state);
    let next = AtomicU64::new(0);
    c.bench_function("score a new transfer", |b| {
        b.iter(|| {
            let id = next.fetch_add(1, Ordering::Relaxed);
            runtime.block_on(service.score_transfer(Request::new(request(id))))
        });
    });
    c.bench_function("answer a retried transfer", |b| {
        b.iter(|| runtime.block_on(service.score_transfer(Request::new(request(0)))));
    });
}

criterion_group!(benches, bench);
criterion_main!(benches);
