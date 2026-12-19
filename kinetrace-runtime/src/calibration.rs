use anyhow::{Result, ensure};
use serde::Deserialize;
use std::{fs::File, path::Path};

#[derive(Deserialize)]
pub struct Calibration {
    source: [u32; 2],
    pub analysis: [u32; 2],
    pub workers: usize,
    #[cfg(feature = "vulkan")]
    pub difference: Option<Backend>,
}
#[cfg(feature = "vulkan")]
#[derive(Deserialize)]
pub struct Backend {
    pub backend: String,
}

impl Calibration {
    pub fn read(path: &Path, source: [u32; 2]) -> Result<Self> {
        let c: Self = serde_json::from_reader(File::open(path)?)?;
        ensure!(
            c.source == source && (1..=8).contains(&c.workers),
            "incompatible calibration"
        );
        Ok(c)
    }
}
