//! The ONNX fraud model trained in `ml/fraud-model`, compiled into the binary.
//!
//! The model and its metadata are embedded at build time, and the model's SHA-256 is checked
//! against the metadata before it is loaded, so the service runs exactly the artefact that
//! passed the training quality gate.

use std::io::Cursor;
use std::sync::Arc;

use serde::Deserialize;
use sha2::{Digest, Sha256};
use tract_onnx::prelude::{
    DatumExt, Framework, InferenceModelExt, IntoRunnable, Tensor, TypedRunnableModel, tvec,
};

use crate::features::FEATURE_COUNT;

const MODEL_BYTES: &[u8] = include_bytes!("../models/fraud-v1.onnx");
const METADATA: &str = include_str!("../models/fraud-v1.json");

/// The parts of the model metadata the service relies on.
#[derive(Clone, Debug, Deserialize)]
pub struct Metadata {
    pub model_version: String,
    pub feature_version: String,
    pub feature_names: Vec<String>,
    pub sha256: String,
    pub golden: Vec<GoldenCase>,
}

/// A transfer, its features and the probability the training runtime gave it.
#[derive(Clone, Debug, Deserialize)]
pub struct GoldenCase {
    pub name: String,
    pub transfer: GoldenTransfer,
    pub features: Vec<f32>,
    pub probability: f64,
}

/// The training code's description of a transfer.
#[derive(Clone, Debug, Deserialize)]
pub struct GoldenTransfer {
    pub amount: f64,
    pub currency: String,
    pub utc_hour: f64,
    pub new_payee: bool,
    pub transfers_last_hour: u32,
    pub typical_amount: Option<f64>,
}

/// Why the embedded model could not be used.
#[derive(Debug)]
pub enum ModelError {
    Metadata(String),
    Checksum { expected: String, actual: String },
    Runtime(String),
}

impl std::fmt::Display for ModelError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Metadata(reason) => write!(f, "model metadata is invalid: {reason}"),
            Self::Checksum { expected, actual } => {
                write!(f, "model checksum {actual} does not match {expected}")
            }
            Self::Runtime(reason) => write!(f, "model runtime failed: {reason}"),
        }
    }
}

impl std::error::Error for ModelError {}

/// A loaded, optimised model ready to score one transfer at a time.
#[derive(Clone)]
pub struct FraudModel {
    plan: Arc<TypedRunnableModel>,
    metadata: Metadata,
}

impl std::fmt::Debug for FraudModel {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("FraudModel")
            .field("model_version", &self.metadata.model_version)
            .finish_non_exhaustive()
    }
}

impl FraudModel {
    /// Loads the model compiled into this binary.
    ///
    /// # Errors
    /// When the metadata does not parse, the checksum does not match or the graph cannot load.
    pub fn embedded() -> Result<Self, ModelError> {
        Self::load(MODEL_BYTES, METADATA)
    }

    /// Loads a model from bytes and checks it against its metadata.
    ///
    /// # Errors
    /// When the metadata does not parse, the checksum does not match or the graph cannot load.
    pub fn load(bytes: &[u8], metadata: &str) -> Result<Self, ModelError> {
        let metadata: Metadata =
            serde_json::from_str(metadata).map_err(|e| ModelError::Metadata(e.to_string()))?;
        if metadata.feature_names.len() != FEATURE_COUNT {
            return Err(ModelError::Metadata(format!(
                "expected {FEATURE_COUNT} features, metadata lists {}",
                metadata.feature_names.len()
            )));
        }
        let actual = hex(&Sha256::digest(bytes));
        if actual != metadata.sha256 {
            return Err(ModelError::Checksum {
                expected: metadata.sha256,
                actual,
            });
        }
        let runtime = |e: tract_onnx::prelude::TractError| ModelError::Runtime(e.to_string());
        let plan = tract_onnx::onnx()
            .model_for_read(&mut Cursor::new(bytes))
            .map_err(runtime)?
            .with_input_fact(0, f32::fact([1, FEATURE_COUNT]).into())
            .map_err(runtime)?
            .into_optimized()
            .map_err(runtime)?
            .into_runnable()
            .map_err(runtime)?;
        Ok(Self { plan, metadata })
    }

    /// The model's version, reported with every decision.
    #[must_use]
    pub fn version(&self) -> &str {
        &self.metadata.model_version
    }

    /// The metadata the model shipped with.
    #[must_use]
    pub fn metadata(&self) -> &Metadata {
        &self.metadata
    }

    /// Probability that a transfer with these features is fraud.
    ///
    /// # Errors
    /// When the runtime fails; callers fall back to the rules.
    pub fn probability(&self, features: &[f32; FEATURE_COUNT]) -> Result<f64, ModelError> {
        let runtime = |e: tract_onnx::prelude::TractError| ModelError::Runtime(e.to_string());
        let input = Tensor::from_shape(&[1, FEATURE_COUNT], features).map_err(runtime)?;
        let outputs = self.plan.run(tvec!(input.into())).map_err(runtime)?;
        let output = outputs
            .first()
            .ok_or_else(|| ModelError::Runtime("the model returned no output".into()))?;
        let view = output.to_plain_array_view::<f32>().map_err(runtime)?;
        let probability = view
            .iter()
            .next()
            .copied()
            .ok_or_else(|| ModelError::Runtime("the model returned an empty output".into()))?;
        if probability.is_finite() {
            Ok(f64::from(probability))
        } else {
            Err(ModelError::Runtime(
                "the model returned a non-finite probability".into(),
            ))
        }
    }
}

fn hex(bytes: &[u8]) -> String {
    use std::fmt::Write;
    bytes.iter().fold(String::with_capacity(64), |mut out, b| {
        let _ = write!(out, "{b:02x}");
        out
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::features::{TransferFacts, features};

    fn model() -> FraudModel {
        match FraudModel::embedded() {
            Ok(model) => model,
            Err(error) => panic!("the embedded model must load: {error}"),
        }
    }

    #[test]
    fn embedded_model_matches_its_metadata() {
        let model = model();
        assert_eq!(model.version(), "fraud-v1");
        assert_eq!(model.metadata().feature_version, "features-v1");
        assert!(format!("{model:?}").contains("fraud-v1"));
    }

    /// The same transfers give the same features and, within float tolerance, the same
    /// probabilities here as in the training code's ONNX reference runtime.
    #[test]
    fn golden_vectors_agree_with_the_training_runtime() {
        let model = model();
        assert!(!model.metadata().golden.is_empty());
        for case in &model.metadata().golden {
            let t = &case.transfer;
            let x = features(&TransferFacts {
                amount: t.amount,
                currency: t.currency.clone(),
                utc_hour: t.utc_hour,
                new_payee: t.new_payee,
                transfers_last_hour: t.transfers_last_hour,
                typical_amount: t.typical_amount,
            });
            for (ours, theirs) in x.iter().zip(&case.features) {
                assert!(
                    (ours - theirs).abs() < 1e-5,
                    "{}: features differ",
                    case.name
                );
            }
            let p = match model.probability(&x) {
                Ok(p) => p,
                Err(error) => panic!("{}: {error}", case.name),
            };
            assert!(
                (p - case.probability).abs() < 1e-5,
                "{}: {p} != {}",
                case.name,
                case.probability
            );
        }
    }

    #[test]
    fn a_tampered_model_is_refused() {
        let mut bytes = MODEL_BYTES.to_vec();
        bytes.push(0);
        assert!(matches!(
            FraudModel::load(&bytes, METADATA),
            Err(ModelError::Checksum { .. })
        ));
        assert!(matches!(
            FraudModel::load(MODEL_BYTES, "{}"),
            Err(ModelError::Metadata(_))
        ));
        let wrong_features = METADATA.replacen("\"log_amount\",", "", 1);
        assert!(matches!(
            FraudModel::load(MODEL_BYTES, &wrong_features),
            Err(ModelError::Metadata(_))
        ));
        let garbage = b"not a model";
        let metadata = METADATA.replace(&model().metadata().sha256, &hex(&Sha256::digest(garbage)));
        let error = FraudModel::load(garbage, &metadata).err();
        assert!(matches!(error, Some(ModelError::Runtime(_))));
        assert!(error.is_some_and(|e| e.to_string().starts_with("model runtime failed")));
    }

    #[test]
    fn errors_explain_themselves() {
        let checksum = ModelError::Checksum {
            expected: "a".into(),
            actual: "b".into(),
        };
        assert_eq!(checksum.to_string(), "model checksum b does not match a");
        assert!(
            ModelError::Metadata("x".into())
                .to_string()
                .contains("metadata")
        );
    }
}
