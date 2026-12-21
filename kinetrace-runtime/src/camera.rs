use crate::{GAP_US, Rect, Sample, State};
use anyhow::{Result, ensure};

/// Transform a view coordinate into the upright recording, via the common sensor area.
/// The preview is fitted and centered, then zoomed. FOVs are normalized sensor crops.
pub fn unproject(
    point: [f32; 2],
    view: [f32; 2],
    preview: [f32; 2],
    rotation: i32,
    mirror: bool,
    zoom: f32,
    fovs: [Rect; 2],
) -> Option<[f32; 2]> {
    let [mut w, mut h] = preview;
    if rotation % 180 != 0 {
        std::mem::swap(&mut w, &mut h);
    }
    let scale = (view[0] / w).min(view[1] / h) * zoom;
    let u = (point[0] - view[0] * 0.5) / (scale * w) + 0.5;
    let v = (point[1] - view[1] * 0.5) / (scale * h) + 0.5;
    let inside = |x: f32| (0.0..=1.0).contains(&x);
    if !inside(u) || !inside(v) || zoom <= 0. {
        return None;
    }
    let u = if mirror { 1. - u } else { u };
    let (a, b) = match rotation {
        0 => (u, v),
        90 => (v, 1. - u),
        180 => (1. - u, 1. - v),
        270 => (1. - v, u),
        _ => return None,
    };
    let [[x, y, p, q], [i, j, r, s]] = fovs;
    let (a, b) = ((x + a * p - i) / r, (y + b * q - j) / s);
    let pos = match rotation {
        90 => [1. - b, a],
        180 => [1. - a, 1. - b],
        270 => [b, 1. - a],
        _ => [a, b],
    };
    pos.into_iter().all(inside).then_some(pos)
}

/// Evaluate at presentation time. Never blend across a target switch or an occlusion.
pub fn interpolate(samples: &[Sample], time: i64) -> Option<Sample> {
    let k = samples.partition_point(|s| s.pts_us <= time);
    let mut a = *samples.get(k.checked_sub(1)?)?;
    let elapsed = time - a.pts_us;
    // Background motion is independent of the subject state. The object
    // angle may only be interpolated across a continuous, reliable track.
    if elapsed > 0
        && let Some(b) = samples.get(k)
        && b.pts_us - a.pts_us <= GAP_US
        && let (Some(m), Some(next)) = (&mut a.motion, b.motion)
    {
        let t = elapsed as f32 / (b.pts_us - a.pts_us) as f32;
        let n =
            if a.track_id == b.track_id && a.state == State::Tracked && b.state == State::Tracked {
                5
            } else {
                4
            };
        for i in 0..n {
            m[i] += (next[i] - m[i]) * t;
        }
    }
    if elapsed == 0 {
        return Some(a);
    }
    if let Some(b) = samples.get(k)
        && a.track_id == b.track_id
        && a.state == State::Tracked
        && b.state == State::Tracked
        && b.pts_us - a.pts_us <= GAP_US
    {
        let t = elapsed as f32 / (b.pts_us - a.pts_us) as f32;
        for i in 0..4 {
            a.box_xywh[i] += (b.box_xywh[i] - a.box_xywh[i]) * t;
        }
        for i in 0..2 {
            a.velocity[i] += (b.velocity[i] - a.velocity[i]) * t;
        }
    } else if matches!(a.state, State::Tracked | State::Predicted) {
        let last = if a.state == State::Tracked {
            a.pts_us
        } else {
            samples[..k]
                .iter()
                .rev()
                .take_while(|s| s.track_id == a.track_id && time - s.pts_us <= GAP_US)
                .find(|s| s.state == State::Tracked)
                .map_or(-GAP_US, |s| s.pts_us)
        };
        if time - last > GAP_US {
            a.state = State::Lost;
            a.velocity = [0.; 2];
        } else {
            let frac = elapsed as f32 / (GAP_US - (a.pts_us - last)).max(1) as f32;
            for i in 0..2 {
                a.box_xywh[i] = (a.box_xywh[i]
                    + a.velocity[i] * elapsed as f32 * 1e-6 * (1. - 0.5 * frac))
                    .clamp(0., (1. - a.box_xywh[i + 2]).max(0.));
                a.velocity[i] *= 1. - frac;
            }
            a.state = State::Predicted;
        }
    }
    a.pts_us = time;
    Some(a)
}

#[derive(Clone)]
pub struct Camera {
    fit: Option<[f32; 2]>,
    size: [f32; 2],
    center: [f32; 2],
    speed: [f32; 2],
    last: Option<i64>,
    dead: f32,
}
impl Camera {
    pub fn new(source: [u32; 2], crop: [u32; 2], dead: f32) -> Result<Self> {
        ensure!(
            (0.0..0.5).contains(&dead) && (0..2).all(|i| crop[i] >= 2 && crop[i] <= source[i]),
            "invalid crop or dead zone"
        );
        Ok(Self {
            fit: None,
            size: std::array::from_fn(|i| crop[i] as f32 / source[i] as f32),
            center: [0.5; 2],
            speed: [0.; 2],
            last: None,
            dead,
        })
    }
    /// Keep a large subject in frame, preserving the output aspect ratio.
    /// The fixed crop remains the closest view and is the default for replay.
    pub fn fit_subject(mut self) -> Self {
        self.fit = Some(self.size);
        self
    }

    fn accommodate(&mut self, rect: Rect, dt: f32, base: [f32; 2]) {
        let limit = 1. / base[0].max(base[1]);
        let required = (rect[2] / base[0]).max(rect[3] / base[1]).clamp(1., limit);
        let target = (1.12 * (rect[2] / base[0]).max(rect[3] / base[1])).clamp(1., limit);
        let current = self.size[0] / base[0];
        // Expand as soon as the subject would clip. Ease back in more
        // slowly so a few partial masks cannot cause an abrupt zoom.
        let rate = if target > current { 8. } else { 1.2 };
        let next = if self.last.is_none() {
            target
        } else {
            (current + (target - current) * (1. - (-dt * rate).exp())).max(required)
        };
        self.size = base.map(|n| (n * next).min(1.));
    }

    pub fn update(&mut self, time: i64, sample: Option<Sample>) -> Rect {
        if let Some(s) = sample.filter(|s| matches!(s.state, State::Tracked | State::Predicted)) {
            let dt = self
                .last
                .map_or(0., |t| ((time - t) as f32 * 1e-6).clamp(0., 0.1));
            if let Some(base) = self.fit
                && s.state == State::Tracked
            {
                self.accommodate(s.box_xywh, dt, base);
            }
            for i in 0..2 {
                let half = self.size[i] / 2.;
                let subject = s.box_xywh[i] + s.box_xywh[i + 2] * 0.5;
                let bound = |p: f32| {
                    let p = if self.fit.is_some() && s.state == State::Tracked {
                        let space = (self.size[i] - s.box_xywh[i + 2]).max(0.) * 0.5;
                        p.clamp(subject - space, subject + space)
                    } else {
                        p
                    };
                    p.clamp(half, 1. - half)
                };
                if self.last.is_none() {
                    self.center[i] = bound(subject);
                    continue;
                }
                let drift = subject - self.center[i];
                let lead = (s.velocity[i] * 0.32).clamp(-half * 0.42, half * 0.42);
                let error =
                    if drift.abs() <= self.dead * self.size[i] && self.speed[i].abs() < 0.001 {
                        0.
                    } else {
                        bound(subject + lead) - self.center[i]
                    };
                let target_speed = (5. * error).clamp(-0.85, 0.85);
                self.speed[i] += (target_speed - self.speed[i]).clamp(-2.8 * dt, 2.8 * dt);
                let next = self.center[i] + self.speed[i] * dt;
                self.center[i] = bound(next);
                if next != self.center[i] {
                    self.speed[i] = 0.;
                }
            }
            self.last = Some(time);
        } else if self.last.is_some() {
            self.speed = [0.; 2];
            self.last = Some(time);
        }
        [
            self.center[0] - self.size[0] * 0.5,
            self.center[1] - self.size[1] * 0.5,
            self.size[0],
            self.size[1],
        ]
    }
    pub fn at(&mut self, samples: &[Sample], time: i64, lookahead: i64) -> Rect {
        let current = interpolate(samples, time);
        let future = if lookahead > 0 {
            interpolate(samples, time + lookahead)
        } else {
            None
        };
        let chosen = match (current, future) {
            (Some(a), Some(b))
                if a.track_id == b.track_id
                    && a.state == State::Tracked
                    && b.state == State::Tracked =>
            {
                Some(b)
            }
            _ => current,
        };
        self.update(time, chosen)
    }
}
