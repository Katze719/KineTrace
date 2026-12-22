use serde_json::Value;
use std::{error::Error, path::Path, process::Command};

fn main() -> Result<(), Box<dyn Error>> {
    // Android links the same sources and the Rust static archive in the NDK.
    if std::env::var("CARGO_CFG_TARGET_OS")? == "android" {
        return Ok(());
    }

    println!("cargo:rerun-if-changed=../mcpp.toml");
    for file in ["mcpp.toml", "src", "include"] {
        println!("cargo:rerun-if-changed=../kinetrace-core/{file}");
    }

    let out = Command::new("mcpp")
        .current_dir("..")
        .args(["build", "-p", "kinetrace-core", "--message-format", "json"])
        .output()
        .map_err(|err| format!("Failed to run mcpp: {err}"))?;
    if !out.status.success() {
        return Err(format!(
            "mcpp build failed ({})\n{}\n{}",
            out.status,
            String::from_utf8_lossy(&out.stderr),
            String::from_utf8_lossy(&out.stdout)
        )
        .into());
    }

    // The final JSON line summarizes the build, including cached artifacts.
    let summary = std::str::from_utf8(&out.stdout)?
        .lines()
        .next_back()
        .ok_or("Missing mcpp build result")?;
    let result: Value = serde_json::from_str(summary)?;
    let lib = result["data"]["artifacts"]
        .as_array()
        .ok_or("Missing artifacts in mcpp build result")?
        .iter()
        .find(|a| a["kind"] == "static" && a["name"] == "kinetrace_core")
        .ok_or("mcpp did not build the kinetrace_core static library")?;
    let dir = lib["path"]
        .as_str()
        .and_then(|path| Path::new(path).parent())
        .ok_or("Missing kinetrace_core library path")?;

    println!("cargo:rustc-link-search=native={}", dir.display());
    println!("cargo:rustc-link-lib=static=kinetrace_core");
    println!("cargo:rustc-link-lib=stdc++");
    Ok(())
}
