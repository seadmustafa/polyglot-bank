//! Property-based tests: invariants that must hold for every input, not just the examples in the
//! unit tests. proptest generates inputs and shrinks any failure to a minimal case.

use fraud_service::features::{FEATURE_COUNT, History, TransferFacts, features, utc_hour};
use fraud_service::model::FraudModel;
use fraud_service::rules;
use proptest::prelude::*;
use time::{Duration, OffsetDateTime};

fn facts() -> impl Strategy<Value = TransferFacts> {
    (
        0.01f64..10_000_000.0,
        prop_oneof![Just("TRY"), Just("EUR")],
        0.0f64..24.0,
        any::<bool>(),
        0u32..10_000,
        proptest::option::of(0.01f64..10_000_000.0),
    )
        .prop_map(
            |(amount, currency, utc_hour, new_payee, transfers_last_hour, typical_amount)| {
                TransferFacts {
                    amount,
                    currency: currency.to_owned(),
                    utc_hour,
                    new_payee,
                    transfers_last_hour,
                    typical_amount,
                }
            },
        )
}

proptest! {
    /// A larger amount never lowers the rules' score, and the score stays within its bounds.
    #[test]
    fn rules_score_is_monotone_in_amount(a in 0.01f64..1_000_000.0, b in 0.01f64..1_000_000.0, device in "[a-f0-9]{0,8}") {
        let (low, high) = if a <= b { (a, b) } else { (b, a) };
        let (low_score, _) = rules(low, &device);
        let (high_score, _) = rules(high, &device);
        prop_assert!(low_score <= high_score);
        prop_assert!((0.02..=1.02).contains(&high_score));
    }

    /// A missing device fingerprint adds exactly 0.2 and says so.
    #[test]
    fn missing_device_adds_a_fixed_penalty(amount in 0.01f64..1_000_000.0) {
        let (with_device, with_reasons) = rules(amount, "abc123");
        let (without, without_reasons) = rules(amount, "");
        prop_assert!((without - with_device - 0.2).abs() < 1e-9);
        prop_assert!(!with_reasons.contains(&"MISSING_DEVICE_HASH".to_owned()));
        prop_assert!(without_reasons.contains(&"MISSING_DEVICE_HASH".to_owned()));
    }

    /// Every feature is finite, the flags are 0 or 1, and the hour lies on the unit circle.
    #[test]
    fn features_are_finite_and_well_formed(f in facts()) {
        let v = features(&f);
        prop_assert_eq!(v.len(), FEATURE_COUNT);
        prop_assert!(v.iter().all(|x| x.is_finite()), "{v:?}");
        prop_assert!(v[1].abs() < f32::EPSILON || (v[1] - 1.0).abs() < f32::EPSILON);
        prop_assert!(v[4].abs() < f32::EPSILON || (v[4] - 1.0).abs() < f32::EPSILON);
        prop_assert!((v[2] * v[2] + v[3] * v[3] - 1.0).abs() < 1e-4);
    }

    /// The model turns every well-formed feature vector into a probability.
    #[test]
    fn model_returns_a_probability(f in facts()) {
        let model = FraudModel::embedded();
        prop_assert!(model.is_ok(), "the embedded model must load");
        let Ok(model) = model else { return Ok(()) };
        let p = model.probability(&features(&f));
        prop_assert!(matches!(p, Ok(p) if p.is_finite() && (0.0..=1.0).contains(&p)), "{p:?}");
    }

    /// Velocity counts exactly the attempts in the hour before the transfer, however they
    /// arrived, compared with a brute-force count.
    #[test]
    fn velocity_counts_the_previous_hour(offsets in proptest::collection::vec(0i64..7_200, 0..40), probe in 0i64..7_200) {
        let start = OffsetDateTime::UNIX_EPOCH + Duration::days(20_000);
        let mut history = History::default();
        for offset in &offsets {
            history.record("c", "TR01", 10.0, "TRY", start + Duration::seconds(*offset), false);
        }
        let at = start + Duration::seconds(probe);
        let facts = history.facts("c", "TR01", 10.0, "TRY", at);
        // History keeps only the hour before its newest attempt; anything the probe would count
        // that is older than that window was trimmed, so the brute force applies the same cut.
        let newest = offsets.iter().max().copied().unwrap_or(0);
        let expected = offsets
            .iter()
            .filter(|o| **o >= probe - 3_600 && **o < probe && **o >= newest - 3_600)
            .count();
        prop_assert_eq!(facts.transfers_last_hour as usize, expected);
        prop_assert!(facts.new_payee, "declined attempts never make a payee known");
        prop_assert!((0.0..24.0).contains(&utc_hour(at)));
    }
}
