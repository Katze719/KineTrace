fn main() {
    let out = std::path::PathBuf::from(std::env::var("OUT_DIR").unwrap());
    println!("cargo:rerun-if-changed=src/events.bpf.c");
    libbpf_cargo::SkeletonBuilder::new()
        .source("src/events.bpf.c")
        .build_and_generate(out.join("events.skel.rs"))
        .expect("compile CO-RE scheduler probes");
}
