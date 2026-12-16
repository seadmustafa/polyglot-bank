//! Feature set v1, computed exactly as `ml/fraud-model/src/fraud_model/features.py` does.
//!
//! The order and formulas are the contract with the trained model; the golden vectors in the
//! model's metadata check that both sides agree.

use std::collections::{HashMap, HashSet, VecDeque};
use std::f64::consts::PI;

use time::{Duration, OffsetDateTime};

/// Number of model inputs.
pub const FEATURE_COUNT: usize = 7;

/// What the scorer knows about one transfer when it is submitted.
#[derive(Clone, Debug, PartialEq)]
pub struct TransferFacts {
    pub amount: f64,
    pub currency: String,
    /// Hour of day in UTC, with minutes and seconds as a fraction, in `[0, 24)`.
    pub utc_hour: f64,
    pub new_payee: bool,
    /// The customer's earlier transfers submitted in the hour before this one.
    pub transfers_last_hour: u32,
    /// Mean of the customer's earlier approved transfers in the same currency.
    pub typical_amount: Option<f64>,
}

/// Returns the model input for one transfer, in the feature set's order.
#[must_use]
pub fn features(facts: &TransferFacts) -> [f32; FEATURE_COUNT] {
    let angle = 2.0 * PI * facts.utc_hour / 24.0;
    let ratio = facts
        .typical_amount
        .map_or(0.0, |typical| ((facts.amount + 1.0) / (typical + 1.0)).ln());
    let values = [
        facts.amount.ln_1p(),
        if facts.currency == "EUR" { 1.0 } else { 0.0 },
        angle.sin(),
        angle.cos(),
        if facts.new_payee { 1.0 } else { 0.0 },
        f64::from(facts.transfers_last_hour).ln_1p(),
        ratio,
    ];
    // The model runs in f32; the precision lost here is far below what moves a decision.
    #[allow(clippy::cast_possible_truncation)]
    values.map(|value| value as f32)
}

/// Hour of day in UTC as a fraction, for example 13.5 for 13:30.
#[must_use]
pub fn utc_hour(at: OffsetDateTime) -> f64 {
    let at = at.to_offset(time::UtcOffset::UTC);
    f64::from(at.hour()) + f64::from(at.minute()) / 60.0 + f64::from(at.second()) / 3600.0
}

#[derive(Debug, Default)]
struct Customer {
    payees: HashSet<String>,
    recent: VecDeque<OffsetDateTime>,
    totals: HashMap<String, (f64, u32)>,
}

/// One customer's recent behaviour, kept in memory by this instance.
///
/// It starts empty on every restart, so a restarted scorer sees every payee as new and every
/// customer as having no usual amount until they transfer again. See ADR 0012.
#[derive(Debug, Default)]
pub struct History {
    customers: HashMap<String, Customer>,
}

impl History {
    /// Facts for a transfer about to be scored, from what this customer did before.
    #[must_use]
    pub fn facts(
        &self,
        customer_id: &str,
        destination_iban: &str,
        amount: f64,
        currency: &str,
        submitted_at: OffsetDateTime,
    ) -> TransferFacts {
        let customer = self.customers.get(customer_id);
        let window_start = submitted_at - Duration::HOUR;
        let transfers_last_hour = customer.map_or(0, |c| {
            let count = c
                .recent
                .iter()
                .filter(|at| **at >= window_start && **at < submitted_at)
                .count();
            u32::try_from(count).unwrap_or(u32::MAX)
        });
        let typical_amount = customer
            .and_then(|c| c.totals.get(currency))
            .map(|(sum, count)| sum / f64::from(*count));
        TransferFacts {
            amount,
            currency: currency.to_owned(),
            utc_hour: utc_hour(submitted_at),
            new_payee: customer.is_none_or(|c| !c.payees.contains(destination_iban)),
            transfers_last_hour,
            typical_amount,
        }
    }

    /// Records a scored transfer. Every attempt counts towards velocity; only approved transfers
    /// make a payee known and shape the customer's usual amount.
    pub fn record(
        &mut self,
        customer_id: &str,
        destination_iban: &str,
        amount: f64,
        currency: &str,
        submitted_at: OffsetDateTime,
        approved: bool,
    ) {
        let customer = self.customers.entry(customer_id.to_owned()).or_default();
        customer.recent.push_back(submitted_at);
        let newest = customer
            .recent
            .iter()
            .max()
            .copied()
            .unwrap_or(submitted_at);
        customer.recent.retain(|at| *at >= newest - Duration::HOUR);
        if approved {
            customer.payees.insert(destination_iban.to_owned());
            let total = customer
                .totals
                .entry(currency.to_owned())
                .or_insert((0.0, 0));
            total.0 += amount;
            total.1 = total.1.saturating_add(1);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use time::macros::datetime;

    fn facts() -> TransferFacts {
        TransferFacts {
            amount: 99.0,
            currency: "TRY".into(),
            utc_hour: 6.0,
            new_payee: true,
            transfers_last_hour: 3,
            typical_amount: Some(49.0),
        }
    }

    fn close(a: f32, b: f64) -> bool {
        (f64::from(a) - b).abs() < 1e-6
    }

    #[test]
    fn features_follow_the_published_formulas() {
        let x = features(&facts());
        assert!(close(x[0], 100f64.ln()));
        assert!(close(x[1], 0.0));
        assert!(close(x[2], 1.0));
        assert!(close(x[3], 0.0));
        assert!(close(x[4], 1.0));
        assert!(close(x[5], 4f64.ln()));
        assert!(close(x[6], 2f64.ln()));

        let eur = features(&TransferFacts {
            currency: "EUR".into(),
            new_payee: false,
            typical_amount: None,
            ..facts()
        });
        assert!(close(eur[1], 1.0));
        assert!(close(eur[4], 0.0));
        assert!(close(eur[6], 0.0));
    }

    #[test]
    fn utc_hour_converts_offsets_and_counts_minutes() {
        assert!((utc_hour(datetime!(2026-12-16 16:30:00 +03:00)) - 13.5).abs() < 1e-9);
        assert!((utc_hour(datetime!(2026-12-16 00:00:36 UTC)) - 0.01).abs() < 1e-9);
    }

    #[test]
    fn history_tracks_payees_velocity_and_usual_amounts() {
        let mut history = History::default();
        let start = datetime!(2026-12-16 10:00:00 UTC);
        let first = history.facts("c", "TR01", 100.0, "TRY", start);
        assert!(first.new_payee);
        assert_eq!(first.transfers_last_hour, 0);
        assert_eq!(first.typical_amount, None);

        history.record("c", "TR01", 100.0, "TRY", start, true);
        history.record(
            "c",
            "TR02",
            300.0,
            "TRY",
            start + Duration::minutes(10),
            true,
        );
        history.record(
            "c",
            "TR03",
            9_000.0,
            "TRY",
            start + Duration::minutes(20),
            false,
        );

        let later = history.facts("c", "TR01", 50.0, "TRY", start + Duration::minutes(30));
        assert!(!later.new_payee);
        assert_eq!(later.transfers_last_hour, 3);
        assert_eq!(later.typical_amount, Some(200.0));
        assert!(history.facts("c", "TR03", 50.0, "TRY", start).new_payee);
        assert_eq!(
            history
                .facts("c", "TR01", 5.0, "EUR", start + Duration::minutes(30))
                .typical_amount,
            None
        );

        let next_day = history.facts("c", "TR01", 50.0, "TRY", start + Duration::days(1));
        assert_eq!(next_day.transfers_last_hour, 0);
        history.record("c", "TR01", 50.0, "TRY", start + Duration::days(1), true);
        assert_eq!(
            history
                .facts(
                    "c",
                    "TR01",
                    50.0,
                    "TRY",
                    start + Duration::days(1) + Duration::SECOND
                )
                .transfers_last_hour,
            1
        );
        assert!(
            history
                .facts("someone-else", "TR01", 1.0, "TRY", start)
                .new_payee
        );
    }
}
