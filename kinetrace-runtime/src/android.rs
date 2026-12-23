// Accessed on a single camera handler. No Java references or camera buffers escape a call.
use super::*;
use runtime::Adaptive;
use stabilization::Stabilizer;
use std::{
    ffi::{CStr, c_char},
    fs::File,
    io::{BufReader, BufWriter, Write},
    time::Instant,
};

struct Frame {
    sample: Sample,
    cost: u64,
    age: i64,
    thermal: i32,
    quality: u8,
    change: Option<&'static str>,
}

pub struct Live {
    tracker: Tracker,
    comparison: Option<Comparison>,
    camera: Stabilizer,
    options: u32,
    motion: [f32; 4],
    video: bool,
    header: Header,
    rotated: Vec<u8>,
    policy: Adaptive,
    frames: Vec<Frame>,
    recording: bool,
    id: u64,
    square: bool,
}
fn oriented(w: u32, h: u32, rotation: i32) -> [u32; 2] {
    if rotation % 180 == 0 { [w, h] } else { [h, w] }
}

#[unsafe(no_mangle)]
pub extern "C" fn live_new(
    w: u32,
    h: u32,
    aw: u32,
    ah: u32,
    rotation: i32,
    realtime: bool,
) -> *mut Live {
    let source = oriented(w, h, rotation);
    let analysis = oriented(aw, ah, rotation);
    let Ok(tracker) = Tracker::new(analysis) else {
        return std::ptr::null_mut();
    };
    unsafe { kt_hybrid(tracker.inner.as_ptr()) };
    let Ok(camera) = Stabilizer::new(source, source.map(|n| n / 3 * 2), 3) else {
        return std::ptr::null_mut();
    };
    let header = Header {
        source,
        analysis,
        rotation_cw: rotation,
        version: 1,
        coordinates: COORDINATES.into(),
        clock: if realtime {
            "sensor_realtime"
        } else {
            "sensor_unknown"
        }
        .into(),
    };
    Box::into_raw(Box::new(Live {
        tracker,
        comparison: None,
        camera,
        options: 3,
        motion: [0.; 4],
        video: false,
        header,
        rotated: vec![0; (aw * ah) as usize],
        policy: Adaptive::default(),
        frames: Vec::new(),
        recording: false,
        id: 0,
        square: false,
    }))
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn live_destroy(live: *mut Live) {
    if !live.is_null() {
        drop(unsafe { Box::from_raw(live) });
    }
}
unsafe extern "C" {
    fn ATrace_beginSection(name: *const c_char);
    fn ATrace_endSection();
    fn kt_clear_target(tracker: *mut c_void);
    fn kt_stationary_mode(tracker: *mut c_void, enabled: i32);
    fn kt_hybrid(tracker: *mut c_void);
    fn kt_refine(
        tracker: *mut c_void,
        pts: i64,
        rect: *const Rect,
        quality: f32,
        region: *const u8,
    ) -> i32;
    fn kt_video_motion(tracker: *mut c_void, mode: i32);
    fn kt_read_motion(tracker: *const c_void, out: *mut f32);
    fn kt_pose(tracker: *const c_void, out: *mut f32);
    fn kt_reused(tracker: *const c_void) -> i32;
}

// Only a user selection starts a new track. Corrections can arrive after
// multiple camera frames and must never cross a selection boundary.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn live_refine(
    live: &mut Live,
    pts: i64,
    id: u64,
    rect: &Rect,
    quality: f32,
    region: *const u8,
) -> bool {
    id != 0
        && id == live.tracker.id
        && valid_box(*rect)
        && unsafe { kt_refine(live.tracker.inner.as_ptr(), pts, rect, quality, region) != 0 }
}

// Only the explicit preview benchmark creates the second tracker. No image,
// position or absolute camera timestamp is retained in these measurements.
struct Comparison {
    baseline: Tracker,
    previous: i64,
    rows: Vec<Measurement>,
}

struct Measurement {
    interval: i64,
    age: i64,
    baseline_ns: u64,
    preview_ns: u64,
    reused: i32,
    deviation: f32,
    states: [u8; 2],
    confidence: [f32; 2],
    thermal: i32,
    reference_first: bool,
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn live_clear_target(live: &mut Live) {
    if !live.recording && live.comparison.is_none() {
        unsafe {
            kt_clear_target(live.tracker.inner.as_ptr());
            live_format(live, live.square, live.options);
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn live_preview(live: &mut Live, enabled: bool, benchmark: bool) -> bool {
    unsafe {
        live.video = !enabled;
        kt_video_motion(live.tracker.inner.as_ptr(), i32::from(live.video));
        kt_stationary_mode(live.tracker.inner.as_ptr(), i32::from(enabled));
    }
    live.comparison = if enabled && benchmark {
        let Ok(baseline) = Tracker::new(live.header.analysis) else {
            return false;
        };
        Some(Comparison {
            baseline,
            previous: 0,
            rows: Vec::with_capacity(4096),
        })
    } else {
        None
    };
    true
}

impl Comparison {
    fn save(&self, path: &str) -> Result<()> {
        let mut out = BufWriter::new(File::create(path)?);
        writeln!(
            out,
            "interval_us,age_us,baseline_ns,preview_ns,reused,delta_px,baseline_state,preview_state,baseline_confidence,preview_confidence,thermal,reference_first"
        )?;
        for r in &self.rows {
            writeln!(
                out,
                "{},{},{},{},{},{},{},{},{},{},{},{}",
                r.interval,
                r.age,
                r.baseline_ns,
                r.preview_ns,
                r.reused,
                r.deviation,
                r.states[0],
                r.states[1],
                r.confidence[0],
                r.confidence[1],
                r.thermal,
                r.reference_first
            )?;
        }
        out.flush()?;
        Ok(())
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn live_measurements(live: &mut Live, path: *const c_char) -> bool {
    let Ok(path) = unsafe { CStr::from_ptr(path) }.to_str() else {
        return false;
    };
    live.comparison
        .take()
        .is_some_and(|c| !c.rows.is_empty() && c.save(path).is_ok())
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn live_format(live: &mut Live, square: bool, options: u32) {
    live.options = options;
    if live.video {
        let mode = if options & stabilization::START_FRAME != 0 {
            2
        } else {
            1
        };
        unsafe { kt_video_motion(live.tracker.inner.as_ptr(), mode) };
        live.motion = [0.; 4];
    }
    live.square = square;
    let size = live.header.source;
    let mut crop = size.map(|n| n / 3 * 2);
    if square {
        crop = [crop[0].min(crop[1]); 2];
    }
    live.camera = Stabilizer::new(size, crop, options).unwrap();
}
// Stop buffering metadata even when the encoder fails before live_save.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn live_end(live: &mut Live) {
    live.recording = false;
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn live_begin(live: &mut Live) {
    live.frames.clear();
    live.frames.reserve(30 * 60 * 30);
    live.recording = true;
    // The first frame from the recording session replaces the preview reference.
    unsafe { live_format(live, live.square, live.options) };
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn live_frame(
    live: &mut Live,
    data: *const u8,
    len: usize,
    row: usize,
    pixel: usize,
    pts: i64,
    age: i64,
    tap: *const Rect,
    thermal: i32,
    out: &mut [f32; 25],
    debug: *mut c_void,
) -> bool {
    let start = Instant::now();
    let raw = unsafe { std::slice::from_raw_parts(data, len) };
    let rotation = live.header.rotation_cw;
    let [w, h] = live.header.analysis.map(|n| n as usize);
    let (a, b) = if rotation % 180 == 0 { (w, h) } else { (h, w) };
    if row == 0 || pixel == 0 || (b - 1) * row + (a - 1) * pixel >= len {
        return false;
    }
    unsafe {
        ATrace_beginSection(c"prepare Y".as_ptr());
    }
    let (plane, strides) = if rotation == 0 {
        (raw, [row, pixel])
    } else {
        for y in 0..b {
            for x in 0..a {
                let idx = match rotation {
                    90 => x * w + (b - y - 1),
                    180 => (b - y - 1) * w + (a - x - 1),
                    _ => (a - x - 1) * w + y,
                };
                live.rotated[idx] = raw[y * row + x * pixel];
            }
        }
        (&live.rotated[..], [w, 1])
    };
    let selection = unsafe { tap.as_ref() }.map(|&box_xywh| Tap {
        pts_us: pts,
        box_xywh,
    });
    let quality = live.policy.quality;
    unsafe {
        ATrace_endSection();
        ATrace_beginSection(c"tracker".as_ptr());
    }
    let step =
        |t: &mut Tracker| t.step_frame((plane, strides), pts, live.id, selection, quality, debug);
    let mut additional_ns = 0;
    let detection = if let Some(cmp) = live.comparison.as_mut() {
        let timed = |tracker: &mut Tracker| {
            let begin = Instant::now();
            let sample = step(tracker);
            (sample, begin.elapsed().as_nanos() as u64)
        };
        // Alternate ordering so neither path systematically runs on a warm cache.
        let reference_first = live.id.is_multiple_of(2);
        let ((before, baseline_ns), (after, preview_ns)) = if reference_first {
            (timed(&mut cmp.baseline), timed(&mut live.tracker))
        } else {
            let fast = timed(&mut live.tracker);
            (timed(&mut cmp.baseline), fast)
        };
        additional_ns = baseline_ns;
        if let (Ok(a), Ok(b)) = (&before, &after)
            && b.track_id > 0
            && cmp.rows.len() < 4096
        {
            let interval = if cmp.previous == 0 {
                0
            } else {
                pts - cmp.previous
            };
            cmp.previous = pts;
            let delta = |i: usize| (a.box_xywh[i] - b.box_xywh[i]) * live.header.analysis[i] as f32;
            cmp.rows.push(Measurement {
                interval,
                age,
                baseline_ns,
                preview_ns,
                reference_first,
                reused: unsafe { kt_reused(live.tracker.inner.as_ptr()) },
                deviation: delta(0).hypot(delta(1)),
                states: [a.state as u8, b.state as u8],
                confidence: [a.confidence, b.confidence],
                thermal,
            });
        }
        after
    } else {
        step(&mut live.tracker)
    };
    unsafe {
        ATrace_endSection();
    }
    let Ok(mut sample) = detection else {
        return false;
    };
    live.id += 1;
    unsafe {
        ATrace_beginSection(c"crop".as_ptr());
    }
    if live.video {
        let mut m = [0.; 5];
        unsafe { kt_read_motion(live.tracker.inner.as_ptr(), m.as_mut_ptr()) };
        for (total, delta) in live.motion.iter_mut().zip(&mut m) {
            *total += *delta;
            *delta = *total;
        }
        sample.motion = Some(m);
    }
    let crop = live.camera.update(pts, Some(sample));
    unsafe {
        ATrace_endSection();
    }
    let cost = (start.elapsed().as_nanos() as u64).saturating_sub(additional_ns) / 1000;
    let change = live.policy.observe(cost, thermal);
    out[..4].copy_from_slice(&sample.box_xywh);
    out[4..8].copy_from_slice(&crop[..4]);
    out[17] = crop[4];
    // Slot 18 belongs to the JNI converter. Cumulative motion survives
    // coalescing of multiple analysis frames into one preview callback.
    out[19..23].copy_from_slice(&live.motion);
    out[23..25].copy_from_slice(&sample.velocity);
    out[8] = sample.state as u8 as f32;
    out[9] = sample.confidence;
    out[10] = quality as f32;
    out[11] = cost as f32 / 1000.;
    out[12] = sample.track_id as f32;
    unsafe { kt_pose(live.tracker.inner.as_ptr(), out[13..].as_mut_ptr()) };
    if live.recording {
        live.frames.push(Frame {
            sample,
            cost,
            age,
            thermal,
            quality,
            change,
        });
    }
    true
}

impl Live {
    fn save(&mut self, path: &str, origin: i64, duration: i64) -> Result<()> {
        self.recording = false;
        let mut file = BufWriter::new(File::create_new(path)?);
        let mut stats = BufWriter::new(File::create_new(format!("{path}.csv"))?);
        writeln!(
            stats,
            "frame_id,pts_us,analysis_us,input_age_us,thermal,quality,change"
        )?;
        serde_json::to_writer(&mut file, &self.header)?;
        writeln!(file)?;
        let first = self
            .frames
            .first()
            .context("missing sensor time")?
            .sample
            .pts_us;
        // Some HALs give the encoder a different clock. Fall back to the first
        // image from the same repeating request if clocks clearly disagree.
        let base = if (first - origin).abs() > GAP_US {
            first
        } else {
            origin
        };
        let mut count = 0;
        for frame in &self.frames {
            let mut s = frame.sample;
            s.pts_us -= base;
            if s.pts_us < 0 || s.pts_us > duration {
                continue;
            }
            if count == 0 && s.state != State::Idle {
                s.selection = Some(Tap {
                    pts_us: s.pts_us,
                    box_xywh: s.box_xywh,
                });
            } else if let Some(tap) = &mut s.selection {
                tap.pts_us = s.pts_us;
            }
            s.frame_id = count;
            serde_json::to_writer(&mut file, &s)?;
            writeln!(file)?;
            writeln!(
                stats,
                "{count},{},{},{},{},{},{}",
                s.pts_us,
                frame.cost,
                frame.age,
                frame.thermal,
                frame.quality,
                frame.change.unwrap_or("")
            )?;
            count += 1;
        }
        ensure!(count > 0, "no recorded frames");
        file.flush()?;
        stats.flush()?;
        Ok(())
    }
}
use anyhow::Context;
#[unsafe(no_mangle)]
pub unsafe extern "C" fn live_save(
    live: &mut Live,
    path: *const c_char,
    origin: i64,
    duration: i64,
) -> bool {
    let Ok(path) = unsafe { CStr::from_ptr(path) }.to_str() else {
        return false;
    };
    live.save(path, origin, duration).is_ok()
}

// Offline path evaluated on actual video PTS, before Media3 starts rendering.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn path_compute(
    path: *const c_char,
    w: u32,
    h: u32,
    times: *const i64,
    out: *mut f32,
    len: usize,
    options: u32,
) -> bool {
    let Ok(path) = unsafe { CStr::from_ptr(path) }.to_str() else {
        return false;
    };
    let Ok(file) = File::open(path) else {
        return false;
    };
    let Ok((header, samples)) = read_track(BufReader::new(file)) else {
        return false;
    };
    let Ok(camera) = Stabilizer::new(header.source, [w, h], options) else {
        return false;
    };
    let times = unsafe { std::slice::from_raw_parts(times, len) };
    let rects = unsafe { std::slice::from_raw_parts_mut(out, len * 5) };
    for (rect, crop) in rects
        .as_chunks_mut::<5>()
        .0
        .iter_mut()
        .zip(camera.path(&samples, times))
    {
        *rect = crop;
    }
    true
}
