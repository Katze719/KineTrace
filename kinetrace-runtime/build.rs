use std::process::Command;
fn main() {
    // Android links the same sources and the Rust static archive in the NDK.
    if std::env::var("CARGO_CFG_TARGET_OS").unwrap() == "android" {
        return;
    }
    for file in ["mcpp.toml", "src", "include"] {
        println!("cargo:rerun-if-changed=../kinetrace-core/{file}");
    }
    let out = Command::new("mcpp")
        .current_dir("../kinetrace-core")
        .args(["build", "--message-format", "json"])
        .output()
        .expect("mcpp required");
    assert!(
        out.status.success(),
        "{}\n{}",
        String::from_utf8_lossy(&out.stderr),
        String::from_utf8_lossy(&out.stdout)
    );
    let event = String::from_utf8(out.stdout)
        .unwrap()
        .lines()
        .filter_map(|line| serde_json::from_str::<serde_json::Value>(line).ok())
        .find(|v| v["kind"] == "mcpp.build")
        .expect("missing mcpp build result");
    let lib = event["data"]["artifacts"]
        .as_array()
        .unwrap()
        .iter()
        .find(|a| a["name"] == "kinetrace_core")
        .unwrap();
    let dir = std::path::Path::new(lib["path"].as_str().unwrap())
        .parent()
        .unwrap();
    println!("cargo:rustc-link-search=native={}", dir.display());
    println!("cargo:rustc-link-lib=static=kinetrace_core");
    println!("cargo:rustc-link-lib=stdc++");
}
