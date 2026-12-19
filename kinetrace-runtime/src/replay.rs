use crate::media::probe;
use anyhow::{Context, Result, ensure};
use kinetrace_runtime::{
    COORDINATES, Header, Tap, Tracker, preprocess,
    runtime::{Adaptive, Pool, percentiles},
    valid_box,
};
use std::{
    fs::File,
    io::{BufWriter, Read, Write},
    path::PathBuf,
    process::{Command, Stdio},
    sync::mpsc::sync_channel,
    thread,
};

#[derive(clap::Args)]
pub struct Replay {
    /// Record scheduler events for this process and a kt_step latency histogram.
    #[cfg(feature = "bpf")]
    #[arg(long)]
    bpf: Option<PathBuf>,
    video: PathBuf,
    taps: PathBuf,
    output: PathBuf,
    #[arg(long)]
    csv: Option<PathBuf>,
    #[arg(long)]
    trace: Option<PathBuf>,
    #[arg(long,default_value_t=640,value_parser=clap::value_parser!(u32).range(32..=4096))]
    analysis_width: u32,
    #[arg(long,default_value_t=1,value_parser=clap::value_parser!(u32).range(1..=8))]
    workers: u32,
    /// Use the worker count from kinetrace-bench/replay.py.
    #[arg(long, conflicts_with = "workers")]
    calibration: Option<PathBuf>,
    /// Opt in to latency-based quality changes (not deterministic).
    #[arg(long)]
    adaptive: bool,
}

fn now() -> u64 {
    let mut ts = libc::timespec {
        tv_sec: 0,
        tv_nsec: 0,
    };
    unsafe {
        libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut ts);
    }
    ts.tv_sec as u64 * 1_000_000_000 + ts.tv_nsec as u64
}
struct Frame {
    raw: Vec<u8>,
    small: Vec<u8>,
    wait: u64,
    acquired: u64,
    queued: u64,
    start: u64,
    ready: u64,
    tid: i32,
}
impl Replay {
    pub fn run(self) -> Result<()> {
        #[cfg(feature = "bpf")]
        if let Some(path) = self.bpf.clone() {
            return kinetrace_bpf::record(&path, |drain| self.replay(drain));
        }
        self.replay(&|| Ok(()))
    }
    fn replay(self, drain: &dyn Fn() -> Result<()>) -> Result<()> {
        let video = probe(&self.video)?;
        let taps: Vec<Tap> = serde_json::from_reader(File::open(self.taps)?)?;
        ensure!(
            !taps.is_empty()
                && taps.iter().all(|t| t.pts_us >= 0 && valid_box(t.box_xywh))
                && taps.windows(2).all(|p| p[0].pts_us < p[1].pts_us),
            "expected ordered taps with normalized boxes"
        );
        let size = video.size;
        let width = size[0].min(self.analysis_width);
        let analysis = [width, (size[1] * width + size[0] / 2) / size[0]];
        let mut tracker = Tracker::new(analysis)?;
        let mut output = tempfile::NamedTempFile::new_in(self.output.parent().unwrap())?;
        let header = Header {
            version: 1,
            source: size,
            analysis,
            rotation_cw: video.rotation,
            coordinates: COORDINATES.into(),
            clock: "video_pts".to_owned(),
        };
        writeln!(output, "{}", serde_json::to_string(&header)?)?;
        let mut csv = self
            .csv
            .map(File::create_new)
            .transpose()?
            .map(BufWriter::new);
        let mut trace = self
            .trace
            .map(File::create_new)
            .transpose()?
            .map(BufWriter::new);
        if let Some(f) = &mut csv {
            writeln!(f, "pts_us,frame_id,track_id,x,y,w,h,vx,vy,confidence,state")?;
        }
        if let Some(f) = &mut trace {
            writeln!(
                f,
                "frame_id,pts_us,worker_tid,tracker_tid,wait_ns,acquired_ns,queued_ns,start_ns,ready_ns,track_ns,end_ns,quality"
            )?;
        }

        let workers = if let Some(path) = self.calibration {
            let config = crate::calibration::Calibration::read(&path, size)?;
            ensure!(
                analysis == config.analysis,
                "analysis dimensions differ from calibration"
            );
            eprintln!("using {} calibrated workers", config.workers);
            config.workers
        } else {
            self.workers as usize
        };
        let mut decoder = Command::new("ffmpeg")
            .args(["-nostdin", "-v", "error", "-i"])
            .arg(self.video)
            .args([
                "-map",
                "0:v:0",
                "-fps_mode",
                "passthrough",
                "-f",
                "rawvideo",
                "-pix_fmt",
                "gray",
                "pipe:1",
            ])
            .stdout(Stdio::piped())
            .spawn()
            .context("ffmpeg")?;
        let mut pipe = decoder.stdout.take().unwrap();
        let count = video.pts.len();
        let pool = Pool::new(workers + 1, || Frame {
            raw: vec![0; (size[0] * size[1]) as usize],
            small: vec![0; (analysis[0] * analysis[1]) as usize],
            wait: 0,
            acquired: 0,
            queued: 0,
            start: 0,
            ready: 0,
            tid: 0,
        });
        let recycle = pool.recycler();
        let mut costs = Vec::with_capacity(count);
        let mut adaptive = Adaptive::default();
        let mut next = 0;
        let mut failure = None;
        let cancel = std::sync::atomic::AtomicBool::new(false);
        thread::scope(|scope| {
            let mut jobs = vec![];
            let mut results = vec![];
            for _ in 0..workers {
                let (send, recv) = sync_channel::<Frame>(1);
                let (done, take) = sync_channel(1);
                jobs.push(send);
                results.push(take);
                scope.spawn(move || {
                    let tid = unsafe { libc::gettid() };
                    for mut f in recv {
                        f.start = now();
                        f.tid = tid;
                        preprocess(&f.raw, size, &mut f.small, analysis);
                        f.ready = now();
                        if done.send(f).is_err() {
                            break;
                        }
                    }
                });
            }
            // Round-robin dispatch, ordered consumption by the single stateful tracker.
            let stop = &cancel;
            let reader = scope.spawn(move || -> Result<()> {
                for i in 0..count {
                    let t = now();
                    let Some(mut frame) = pool.take(stop) else {
                        return Ok(());
                    };
                    frame.wait = t;
                    frame.acquired = now();
                    pipe.read_exact(&mut frame.raw)
                        .context("short decoded frame")?;
                    frame.queued = now();
                    if jobs[i % workers].send(frame).is_err() {
                        return Ok(());
                    }
                }
                ensure!(pipe.read(&mut [0u8])? == 0, "more frames than timestamps");
                Ok(())
            });
            let consume = || -> Result<()> {
                let tid = unsafe { libc::gettid() };
                for (id, &pts_us) in video.pts.iter().enumerate() {
                    let f = results[id % workers].recv()?;
                    let start = now();
                    let tap = taps.get(next).copied().filter(|t| t.pts_us <= pts_us);
                    if tap.is_some() {
                        next += 1;
                    }
                    let s = tracker.step(
                        &f.small,
                        [width as usize, 1],
                        pts_us,
                        id as u64,
                        tap,
                        adaptive.quality,
                    )?;
                    let end = now();
                    let age = (end - f.queued) / 1000;
                    costs.push(age);
                    let [x, y, w, h] = s.box_xywh;
                    let [vx, vy] = s.velocity;
                    if let Some(file) = &mut csv {
                        writeln!(
                            file,
                            "{pts_us},{id},{},{x},{y},{w},{h},{vx},{vy},{},{}",
                            s.track_id,
                            s.confidence,
                            serde_json::to_value(s.state)?
                        )?;
                    }
                    if let Some(file) = &mut trace {
                        writeln!(
                            file,
                            "{id},{pts_us},{},{tid},{},{},{},{},{},{start},{end},{}",
                            f.tid, f.wait, f.acquired, f.queued, f.start, f.ready, adaptive.quality
                        )?;
                    }
                    if self.adaptive
                        && let Some(reason) = adaptive.observe(age, 0)
                    {
                        eprintln!(
                            "frame={id} quality={} reason={reason} age_us={age}",
                            adaptive.quality
                        );
                    }
                    serde_json::to_writer(&mut output, &s)?;
                    writeln!(output)?;
                    let _ = recycle.send(f);
                    drain()?;
                }
                Ok(())
            };
            // Wake the decoder even if an output error consumed the last free buffer.
            let mut consume = consume;
            if let Err(e) = consume() {
                cancel.store(true, std::sync::atomic::Ordering::Release);
                failure = Some(e);
            }
            drop(results);
            if let Err(e) = reader.join().unwrap() {
                failure = Some(e);
            }
        });
        let status = decoder.wait()?;
        if let Some(err) = failure {
            return Err(err);
        }
        ensure!(status.success(), "decoder failed");
        ensure!(next == taps.len(), "tap outside clip");
        if let Some(f) = &mut csv {
            f.flush()?;
        }
        if let Some(f) = &mut trace {
            f.flush()?;
        }
        output.persist_noclobber(self.output)?;
        eprintln!(
            "frames={count} workers={workers} analysis={analysis:?} latency_us[p50,p95,p99]={:?}",
            percentiles(&mut costs)
        );
        Ok(())
    }
}
