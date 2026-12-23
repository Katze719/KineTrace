//! Video framing in upright source coordinates. Each output is an unrotated
//! normalized crop plus the clockwise angle of its sampling rectangle.
use crate::{
    GAP_US, Sample, State,
    camera::{Camera, interpolate},
};
use anyhow::Result;

pub const FOLLOW: u32 = 1;
pub const FIT: u32 = 2;
pub const PAN: u32 = 4;
pub const ZOOM: u32 = 8;
pub const CAMERA_ROLL: u32 = 16;
pub const SUBJECT_ROLL: u32 = 32;
pub const START_FRAME: u32 = 64;
// Bits 8..15, 16..23 and 24..31 hold intensity and output anchor x/y (%).
pub const CINEMATIC: u32 = 128;

#[derive(Clone, Copy)]
struct SubjectReference {
    id: u64,
    time: i64,
    angle: f32,
    size: f32,
}

#[derive(Clone)]
pub struct Stabilizer {
    camera: Camera,
    cinematic: Option<SubjectReference>,
    crop: [f32; 2],
    source: [f32; 2],
    flags: u32,
    last: Option<(i64, [f32; 5])>,
    shake: [f32; 4],
    reference: Option<(u64, f32)>,
    roll: f32,
}

impl Stabilizer {
    pub fn new(source: [u32; 2], crop: [u32; 2], flags: u32) -> Result<Self> {
        // Start lock temporarily overrides the remembered following controls.
        let flags = if flags & START_FRAME != 0 {
            START_FRAME
        } else {
            flags
        };
        let mut camera = Camera::new(source, crop, 0.1)?;
        if flags & FIT != 0 {
            camera = camera.fit_subject();
        }
        Ok(Self {
            camera,
            cinematic: None,
            crop: std::array::from_fn(|i| crop[i] as f32 / source[i] as f32),
            source: source.map(|x| x as f32),
            flags,
            last: None,
            shake: [0.; 4],
            reference: None,
            roll: 0.,
        })
    }

    /// Integrate relative transforms around the optical center. A later
    /// turn or zoom acts on earlier displacement in source pixel space.
    /// Keep the full displacement even when the visible crop hits an edge.
    fn anchor(&mut self, time: i64, motion: Option<[f32; 5]>) {
        let Some(m) = motion else { return };
        if let Some((_, old)) = self.last {
            let [w, h] = self.source;
            let [x, y, angle, zoom] = self.shake;
            let turn = m[2] - old[2];
            let (sin, cos) = turn.sin_cos();
            let change = (m[3] - old[3]).clamp(-1., 1.);
            let scale = change.exp();
            self.shake = [
                (scale * (cos * x - sin * y * h / w) + (m[0] - old[0])).clamp(-4., 4.),
                (scale * (sin * x * w / h + cos * y) + (m[1] - old[1])).clamp(-4., 4.),
                angle + turn,
                (zoom + change).clamp(-1.5, 1.5),
            ];
        }
        self.last = Some((time, m));
    }

    /// Evaluate a clip at sorted video timestamps. Compose every measured
    /// transform for a fixed view, even when the encoder skips a frame.
    /// Interpolation between samples must not change the next real pose.
    pub fn path<'a>(
        mut self,
        samples: &'a [Sample],
        times: &'a [i64],
    ) -> impl Iterator<Item = [f32; 5]> + 'a {
        let mut next = 0;
        times.iter().map(move |&time| {
            let frame = interpolate(samples, time);
            if self.flags != START_FRAME {
                return self.update(time, frame);
            }
            while let Some(s) = samples.get(next).filter(|s| s.pts_us <= time) {
                self.anchor(s.pts_us, s.motion);
                next += 1;
            }
            self.clone().update(time, frame)
        })
    }

    // Ease from the full frame into a subject-relative view. Measure the
    // anchor in output space, then rotate its offset back into source pixels.
    fn cinematic_crop(&mut self, time: i64, sample: Option<Sample>) -> [f32; 5] {
        let [w, h] = self.crop;
        let full = 1. / w.max(h);
        let centered = [
            (1. - w * full) * 0.5,
            (1. - h * full) * 0.5,
            w * full,
            h * full,
            0.,
        ];
        let Some(subject) = sample.filter(|s| matches!(s.state, State::Tracked | State::Predicted))
        else {
            self.cinematic = None;
            return centered;
        };
        let [x, y, bw, bh] = subject.box_xywh;
        let size = (bw * bh).sqrt().max(0.001);
        let angle = subject.motion.map_or(0., |m| m[4]);
        if self.cinematic.is_none_or(|r| r.id != subject.track_id) {
            if subject.state != State::Tracked {
                return centered;
            }
            self.cinematic = Some(SubjectReference {
                id: subject.track_id,
                time,
                angle,
                size,
            });
        }
        let reference = self.cinematic.unwrap();
        let percent = |shift: u32| ((self.flags >> shift) & 255).min(100) as f32 * 0.01;
        let t = ((time - reference.time) as f32 / 450_000.).clamp(0., 1.);
        let mix = percent(8) * t * t * (3. - 2. * t);
        let roll = (angle - reference.angle) * mix;
        let (sin, cos) = roll.sin_cos();
        let [sw, sh] = self.source;
        let aspect = sw / sh;
        let extent_x = cos.abs() * w + sin.abs() * h / aspect;
        let extent_y = sin.abs() * w * aspect + cos.abs() * h;
        let zoom = (size / reference.size).clamp(0.5, full);
        let scale = (full + mix * (zoom - full)).min(1. / extent_x.max(extent_y));
        let ax = (percent(16) - 0.5) * w * scale;
        let ay = (percent(24) - 0.5) * h * scale;
        let cx = 0.5 + mix * (x + bw * 0.5 - 0.5 - cos * ax + sin * ay / aspect);
        let cy = 0.5 + mix * (y + bh * 0.5 - 0.5 - sin * ax * aspect - cos * ay);
        let mx = (extent_x * scale * 0.5).min(0.5);
        let my = (extent_y * scale * 0.5).min(0.5);
        [
            cx.clamp(mx, 1. - mx) - w * scale * 0.5,
            cy.clamp(my, 1. - my) - h * scale * 0.5,
            w * scale,
            h * scale,
            roll,
        ]
    }

    pub fn update(&mut self, time: i64, sample: Option<Sample>) -> [f32; 5] {
        if self.flags & CINEMATIC != 0 {
            return self.cinematic_crop(time, sample);
        }
        let motion = sample.and_then(|s| s.motion);
        let lock = self.flags & SUBJECT_ROLL != 0;
        let follow = self.flags & FOLLOW != 0 || lock;
        let fixed = self.flags == START_FRAME;
        if fixed {
            self.anchor(time, motion);
        } else if let Some(m) = motion {
            if let Some((t, old)) = self.last
                && (0..=GAP_US).contains(&(time - t))
            {
                let dt = (time - t) as f32 * 1e-6;
                // Subtract the low-pass camera path. A deliberate pan is
                // retained while rapid changes are cancelled by the crop.
                let strength = ((self.flags >> 8) as f32 / 100.).clamp(0., 1.);
                let decay = (-dt / (0.08 + strength * 0.52)).exp();
                for (i, (flag, limit)) in
                    [(PAN, 0.2), (PAN, 0.2), (CAMERA_ROLL, 0.38), (ZOOM, 0.22)]
                        .into_iter()
                        .enumerate()
                {
                    if self.flags & flag != 0 {
                        self.shake[i] =
                            ((self.shake[i] + m[i] - old[i]) * decay).clamp(-limit, limit);
                    }
                }
            } else {
                self.shake = [0.; 4];
            }
            self.last = Some((time, m));
            if lock && let Some(s) = sample.filter(|s| s.state == State::Tracked) {
                if self.reference.is_none_or(|(id, _)| id != s.track_id) {
                    self.reference = Some((s.track_id, m[4]));
                }
                self.roll = m[4] - self.reference.unwrap().1;
            }
        } else {
            self.last = None;
            self.shake = [0.; 4];
            self.roll = 0.;
        }
        let [sw, sh] = self.source;
        let [dx, dy, angle, zoom] = self.shake;
        let scale = zoom.exp();
        let roll = if lock { self.roll } else { angle };
        let (sin, cos) = angle.sin_cos();

        // Follow in de-shaken space so the pan filter doesn't count a
        // hand tremor twice. Subject lock pivots around the target itself.
        let stable = sample.filter(|_| follow).map(|mut s| {
            let [x, y, w, h] = s.box_xywh;
            let u = (x + w * 0.5 - 0.5 - dx) * sw / scale;
            let v = (y + h * 0.5 - 0.5 - dy) * sh / scale;
            s.box_xywh[0] = 0.5 + (cos * u + sin * v) / sw - w * 0.5;
            s.box_xywh[1] = 0.5 + (cos * v - sin * u) / sh - h * 0.5;
            s
        });
        let [x, y, w, h] = self.camera.update(time, stable);
        let u = (x + w * 0.5 - 0.5) * sw;
        let v = (y + h * 0.5 - 0.5) * sh;
        let mut cx = 0.5 + dx + scale * (cos * u - sin * v) / sw;
        let mut cy = 0.5 + dy + scale * (sin * u + cos * v) / sh;
        if lock
            && self.flags & PAN != 0
            && let Some(s) = sample.filter(|s| matches!(s.state, State::Tracked | State::Predicted))
        {
            cx = s.box_xywh[0] + s.box_xywh[2] * 0.5;
            cy = s.box_xywh[1] + s.box_xywh[3] * 0.5;
        }

        // Fit all four corners, in pixels. Using a square normalized space
        // here would distort widescreen video and expose black triangles.
        let (s, c) = roll.sin_cos();
        let extent_x = c.abs() * w + s.abs() * h * sh / sw;
        let extent_y = s.abs() * w * sw / sh + c.abs() * h;
        let max_scale = 1. / extent_x.max(extent_y);
        let factor = if fixed {
            // Reserve a little extra zoom for large shifts. Past that limit
            // slide along the source boundary rather than exposing black.
            let room_x = (1. - 2. * dx.abs()) / extent_x;
            let room_y = (1. - 2. * dy.abs()) / extent_y;
            let desired = scale.clamp(0.65, 1.5).min(max_scale);
            desired.min(room_x.min(room_y).max(desired * 0.8))
        } else if self.flags & 63 == 0 {
            max_scale
        } else {
            scale.min(max_scale)
        };
        let margin_x = (extent_x * factor * 0.5).min(0.5);
        let margin_y = (extent_y * factor * 0.5).min(0.5);
        cx = cx.clamp(margin_x, 1. - margin_x);
        cy = cy.clamp(margin_y, 1. - margin_y);
        [
            cx - w * factor * 0.5,
            cy - h * factor * 0.5,
            w * factor,
            h * factor,
            roll,
        ]
    }
}
