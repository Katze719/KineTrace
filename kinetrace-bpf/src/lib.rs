mod skel {
    include!(concat!(env!("OUT_DIR"), "/events.skel.rs"));
}
use anyhow::{Context, Result, ensure};
use libbpf_rs::{
    MapCore, MapFlags, RingBufferBuilder, UprobeOpts,
    skel::{OpenSkel, SkelBuilder},
};
use std::{
    fs::File,
    io::{BufWriter, Write},
    mem::MaybeUninit,
    path::Path,
};

/// Scope all links to this replay and detach on error as well as success.
pub fn record(
    path: &Path,
    replay: impl FnOnce(&dyn Fn() -> Result<()>) -> Result<()>,
) -> Result<()> {
    let mut object = MaybeUninit::uninit();
    let mut open = skel::EventsSkelBuilder::default().open(&mut object)?;
    let pid = std::process::id();
    open.maps
        .rodata_data
        .as_mut()
        .context("missing rodata")?
        .replay_tgid = pid;
    let loaded = open
        .load()
        .context("BPF needs kernel BTF and tracing permissions")?;
    let executable = std::env::current_exe()?;
    let opts = |retprobe| UprobeOpts {
        retprobe,
        func_name: Some("kt_step".into()),
        ..Default::default()
    };
    let links = [
        loaded.progs.wakeup.attach_raw_tracepoint("sched_wakeup")?,
        loaded
            .progs
            .switched
            .attach_raw_tracepoint("sched_switch")?,
        loaded
            .progs
            .start_step
            .attach_uprobe_with_opts(pid as i32, &executable, 0, opts(false))?,
        loaded
            .progs
            .end_step
            .attach_uprobe_with_opts(pid as i32, &executable, 0, opts(true))?,
    ];
    let mut file = BufWriter::new(File::create_new(path)?);
    writeln!(file, "ns,tid,cpu,event")?;
    let mut ring = RingBufferBuilder::new();
    ring.add(&loaded.maps.events, |bytes| {
        if bytes.len() != 24 {
            return -1;
        }
        let ns = u64::from_ne_bytes(bytes[..8].try_into().unwrap());
        let word = |i: usize| u32::from_ne_bytes(bytes[i..i + 4].try_into().unwrap());
        let Some(event) = ["wake", "out", "in"].get(word(16) as usize) else {
            return -1;
        };
        if writeln!(file, "{ns},{},{},{event}", word(8), word(12)).is_err() {
            return -1;
        }
        0
    })?;
    let reader = ring.build()?;
    let drain = || {
        reader.consume()?;
        Ok(())
    };
    let result = replay(&drain);
    drop(links);
    drain()?;
    drop(reader);
    file.flush()?;
    let mut histogram = [0u64; 33];
    for (i, n) in histogram.iter_mut().enumerate() {
        let value = loaded
            .maps
            .histogram
            .lookup(&(i as u32).to_ne_bytes(), MapFlags::ANY)?
            .context("missing histogram bin")?;
        *n = u64::from_ne_bytes(value.try_into().unwrap());
    }
    eprintln!(
        "kt_step log2(us)={:?} dropped_events={}",
        &histogram[..32],
        histogram[32]
    );
    ensure!(histogram[32] == 0, "incomplete scheduling trace");
    result
}
