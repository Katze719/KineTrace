#[cfg(target_os = "android")]
mod android;
pub mod camera;
#[cfg(any(target_os = "android", test))]
mod effects;
pub mod runtime;
pub mod stabilization;

use anyhow::{Result, ensure};
use serde::{Deserialize, Serialize};
use std::ffi::c_void;

pub const GAP_US: i64 = 250_000;
pub type Rect = [f32; 4];

#[derive(Serialize, Deserialize, Debug, Clone, Copy, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum State {
    Idle,
    Tracked,
    Predicted,
    Lost,
    Select,
}

#[derive(Serialize, Deserialize, Clone, Copy, Debug, PartialEq)]
pub struct Tap {
    pub pts_us: i64,
    pub box_xywh: Rect,
}

#[derive(Serialize, Deserialize, Debug, Clone)]
pub struct Header {
    pub version: u32,
    pub source: [u32; 2],
    pub rotation_cw: i32,
    pub coordinates: String,
    pub analysis: [u32; 2],
    pub clock: String,
}

pub const COORDINATES: &str = "upright-normalized-xywh";

#[derive(Serialize, Deserialize, Debug, Clone, Copy, PartialEq)]
pub struct Sample {
    pub pts_us: i64,
    pub frame_id: u64,
    pub track_id: u64,
    pub box_xywh: Rect,
    pub velocity: [f32; 2],
    pub confidence: f32,
    pub state: State,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub selection: Option<Tap>,
    /// Cumulative camera dx, dy, roll, log scale, and unwrapped subject roll.
    /// Omitted for older clips and Linux replay.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub motion: Option<[f32; 5]>,
}

pub fn valid_box([x, y, w, h]: Rect) -> bool {
    x >= 0. && y >= 0. && w > 0. && h > 0. && x + w <= 1.00001 && y + h <= 1.00001
}

pub fn read_track(reader: impl std::io::BufRead) -> Result<(Header, Vec<Sample>)> {
    let mut lines = reader.lines();
    let header: Header = serde_json::from_str(
        &lines
            .next()
            .ok_or_else(|| anyhow::anyhow!("empty track"))??,
    )?;
    ensure!(
        header.version == 1
            && header.coordinates == COORDINATES
            && header.source.iter().all(|n| *n >= 2),
        "invalid track header"
    );
    let mut data = Vec::new();
    let mut last = -1;
    for line in lines {
        let s: Sample = serde_json::from_str(&line?)?;
        ensure!(
            s.pts_us > last
                && (s.state == State::Idle || valid_box(s.box_xywh))
                && (0.0..=1.0).contains(&s.confidence)
                && s.motion
                    .is_none_or(|m| m.iter().all(|v| v.is_finite() && v.abs() < 1e6)),
            "invalid track at {} us",
            s.pts_us
        );
        last = s.pts_us;
        data.push(s);
    }
    ensure!(!data.is_empty(), "no samples");
    Ok((header, data))
}

#[repr(C)]
struct View {
    data: *const u8,
    w: i32,
    h: i32,
    row: i32,
    pixel: i32,
}
#[repr(C)]
struct Detection {
    rect: Rect,
    velocity: [f32; 2],
    confidence: f32,
    state: i32,
}
unsafe extern "C" {
    fn kt_create(w: i32, h: i32) -> *mut c_void;
    fn kt_destroy(tracker: *mut c_void);
    fn kt_step_debug(
        tracker: *mut c_void,
        view: View,
        time: i64,
        tap: *const Rect,
        quality: i32,
        debug: *mut c_void,
    ) -> Detection;
}

pub struct Tracker {
    inner: std::ptr::NonNull<c_void>,
    size: [u32; 2],
    id: u64,
    last: i64,
}

impl Tracker {
    pub fn new(size: [u32; 2]) -> Result<Self> {
        ensure!(
            size.iter().all(|n| (16..=4096).contains(n)),
            "invalid analysis dimensions"
        );
        let p = unsafe { kt_create(size[0] as i32, size[1] as i32) };
        Ok(Self {
            inner: std::ptr::NonNull::new(p)
                .ok_or_else(|| anyhow::anyhow!("tracker allocation"))?,
            size,
            id: 0,
            last: -1,
        })
    }
    pub fn step(
        &mut self,
        plane: &[u8],
        strides: [usize; 2],
        pts_us: i64,
        frame_id: u64,
        selection: Option<Tap>,
        quality: u8,
    ) -> Result<Sample> {
        self.step_frame(
            (plane, strides),
            pts_us,
            frame_id,
            selection,
            quality,
            std::ptr::null_mut(),
        )
    }

    fn step_frame(
        &mut self,
        (plane, strides): (&[u8], [usize; 2]),
        pts_us: i64,
        frame_id: u64,
        selection: Option<Tap>,
        quality: u8,
        debug: *mut c_void,
    ) -> Result<Sample> {
        let [w, h] = self.size;
        let [row, pixel] = strides;
        ensure!(
            pixel > 0
                && pixel <= i32::MAX as usize / w as usize
                && row <= i32::MAX as usize / h as usize
                && row > (w as usize - 1) * pixel
                && plane.len() > (h as usize - 1) * row + (w as usize - 1) * pixel,
            "invalid plane"
        );
        ensure!(pts_us > self.last, "frame timestamps must increase");
        if let Some(t) = selection {
            ensure!(
                valid_box(t.box_xywh) && t.pts_us >= 0 && t.pts_us <= pts_us,
                "invalid tap"
            );
            self.id += 1;
        }
        let view = View {
            data: plane.as_ptr(),
            w: w as i32,
            h: h as i32,
            row: row as i32,
            pixel: pixel as i32,
        };
        // The camera bridge owns the optional debug output for this call only.
        let det = unsafe {
            kt_step_debug(
                self.inner.as_ptr(),
                view,
                pts_us,
                selection.as_ref().map_or(std::ptr::null(), |t| &t.box_xywh),
                quality.into(),
                debug,
            )
        };
        self.last = pts_us;
        let state = match det.state {
            1 => State::Tracked,
            2 => State::Predicted,
            3 => State::Lost,
            4 => State::Select,
            _ => State::Idle,
        };
        Ok(Sample {
            pts_us,
            frame_id,
            track_id: self.id,
            box_xywh: det.rect,
            velocity: det.velocity,
            confidence: det.confidence,
            state,
            selection,
            motion: None,
        })
    }
}
impl Drop for Tracker {
    fn drop(&mut self) {
        unsafe { kt_destroy(self.inner.as_ptr()) }
    }
}

pub fn preprocess(src: &[u8], source: [u32; 2], out: &mut [u8], analysis: [u32; 2]) {
    unsafe extern "C" {
        fn kt_resize(v: View, out: *mut u8, w: i32, h: i32);
    }
    let [w, h] = source;
    assert!(
        source
            .into_iter()
            .chain(analysis)
            .all(|n| (1..=16384).contains(&n))
    );
    assert_eq!(src.len(), (w * h) as usize);
    assert_eq!(out.len(), (analysis[0] * analysis[1]) as usize);
    let view = View {
        data: src.as_ptr(),
        w: w as i32,
        h: h as i32,
        row: w as i32,
        pixel: 1,
    };
    unsafe {
        kt_resize(
            view,
            out.as_mut_ptr(),
            analysis[0] as i32,
            analysis[1] as i32,
        );
    }
}
