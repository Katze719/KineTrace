mod calibration;
#[cfg(feature = "vulkan")]
mod gpu;
mod media;
mod preview;
mod replay;

use anyhow::{Result, ensure};
use clap::{Parser, Subcommand};
use std::path::PathBuf;

#[derive(Parser)]
#[command(about = "KineTrace · offline tap-to-track")]
struct Cli {
    #[command(subcommand)]
    command: Action,
}
#[derive(Subcommand)]
enum Action {
    /// Preview a grayscale crop or motion mask with ffplay.
    Preview(preview::Preview),
    /// Decode in presentation order and save measurements.
    Replay(replay::Replay),
    /// Render a new MP4 from the saved timeline.
    Export(media::Export),
    /// Save manual corrections from a recording for deterministic replay.
    Taps { track: PathBuf },
}

fn dimensions(v: &str) -> Result<[u32; 2]> {
    let (a, b) = v
        .split_once('x')
        .ok_or_else(|| anyhow::anyhow!("expected WIDTHxHEIGHT"))?;
    let size = [a.parse()?, b.parse()?];
    ensure!(
        size.iter().all(|n| (2..=16384).contains(n) && n % 2 == 0),
        "expected positive even dimensions"
    );
    Ok(size)
}

fn main() -> Result<()> {
    match Cli::parse().command {
        Action::Preview(opt) => opt.run(),
        Action::Replay(opt) => opt.run(),
        Action::Export(opt) => opt.run(),
        Action::Taps { track } => {
            let (_, data) = kinetrace_runtime::read_track(std::io::BufReader::new(
                std::fs::File::open(track)?,
            ))?;
            println!(
                "{}",
                serde_json::to_string_pretty(
                    &data.iter().filter_map(|s| s.selection).collect::<Vec<_>>()
                )?
            );
            Ok(())
        }
    }
}
