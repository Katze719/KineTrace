use kinetrace_runtime::{camera::*, runtime::*, *};

fn subject(pts: i64, x: f32) -> Sample {
    Sample {
        pts_us: pts,
        frame_id: pts as u64,
        track_id: 1,
        box_xywh: [x - 0.05, 0.45, 0.1, 0.1],
        velocity: [0.2, 0.],
        confidence: 1.,
        state: State::Tracked,
        selection: None,
    }
}

#[test]
fn view_to_upright() {
    let full = [0., 0., 1., 1.];
    let view = [100., 100.];
    let src = [200., 100.];
    assert_eq!(
        unproject([50., 24.], view, src, 0, false, 1., [full; 2]),
        None
    );
    assert_eq!(
        unproject([25., 50.], view, src, 0, true, 2., [full; 2]),
        Some([0.625, 0.5])
    );
    for angle in [90, 270] {
        assert_eq!(
            unproject([0., 50.], view, src, angle, false, 1., [full; 2]),
            None
        );
        assert_eq!(
            unproject(
                [25., 25.],
                view,
                src,
                angle,
                false,
                1.,
                [[0.25, 0., 0.5, 1.], full]
            ),
            Some([0., 0.375])
        );
    }
    assert_eq!(
        unproject(
            [50., 25.],
            view,
            src,
            180,
            false,
            1.,
            [full, [0., 0.25, 1., 0.5]]
        ),
        None
    );
}

#[test]
fn missing_frames_and_switches() {
    let a = subject(100_000, 0.2);
    let mut b = subject(200_000, 0.3);
    assert!(interpolate(&[a, b], 99_999).is_none());
    let mid = interpolate(&[a, b], 150_000).unwrap();
    assert!((mid.box_xywh[0] - 0.2).abs() < 0.00001);
    b.track_id = 2;
    let predicted = interpolate(&[a, b], 150_000).unwrap();
    assert_eq!(predicted.track_id, 1);
    assert_eq!(predicted.state, State::Predicted);
    assert_eq!(interpolate(&[a, b], 200_000).unwrap().track_id, 2);
    b.track_id = 1;
    b.pts_us = 500_000;
    assert_eq!(interpolate(&[a, b], 350_000).unwrap().velocity, [0., 0.]);
    assert_eq!(interpolate(&[a, b], 350_001).unwrap().state, State::Lost);
}

#[test]
fn synthetic_pan() {
    let mut c = Camera::new([1920, 1080], [1280, 720], 0.1).unwrap();
    let first = c.update(0, Some(subject(0, 0.5)));
    for t in 1..=4 {
        assert_eq!(c.update(t * 33333, Some(subject(t * 33333, 0.55))), first);
    }
    let mut x = first[0];
    let mut speed = 0.;
    let mut rect = first;
    for n in 5..=90 {
        let t = n * 33333;
        rect = c.update(t, Some(subject(t, 0.95)));
        let v = (rect[0] - x) / 0.033333;
        assert!((0. ..=0.851).contains(&v));
        if rect[0] < 0.33332 {
            assert!((v - speed).abs() < 0.094);
        }
        x = rect[0];
        speed = v;
        assert!(valid_box(rect));
    }
    assert!((x * 1920. - 640.).abs() < 0.1);
    let mut lost = subject(4_000_000, 0.05);
    lost.state = State::Lost;
    assert_eq!(c.update(lost.pts_us, Some(lost)), rect);
    assert!(Camera::new([100, 100], [120, 90], 0.1).is_err());
    let mut full = Camera::new([640, 360], [640, 360], 0.1).unwrap();
    assert_eq!(full.update(0, Some(subject(0, 0.1))), [0., 0., 1., 1.]);
}

#[test]
fn bounded_and_adaptive() {
    let p = Pool::new(1, || vec![1, 2]);
    let frame = p.try_take().unwrap();
    assert!(p.try_take().is_none());
    p.recycler().send(frame).unwrap();
    assert_eq!(p.try_take().unwrap(), [1, 2]);
    let mut a = Adaptive::default();
    for _ in 0..14 {
        assert!(a.observe(33_000, 0).is_none());
    }
    assert_eq!(a.observe(31_000, 0), Some("latency"));
    for _ in 0..15 {
        a.observe(20, 3);
    }
    assert_eq!(a.quality, 2);
    for _ in 0..149 {
        assert!(a.observe(1000, 1).is_none());
    }
    assert_eq!(a.observe(1000, 1), Some("stable"));
    assert_eq!(a.quality, 1);
    assert_eq!(percentiles(&mut [3, 1, 7, 9]), [3, 9, 9]);
}

#[test]
fn abi_rejects_short_views_and_invalid_taps() {
    let mut tracker = Tracker::new([32, 32]).unwrap();
    let tap = Tap {
        pts_us: 0,
        box_xywh: [0.5, 0.5, 0.6, 0.5],
    };
    assert!(tracker.step(&[0; 1023], [32, 1], 0, 0, None, 0).is_err());
    assert!(
        tracker
            .step(&[0; 1024], [32, 1], 0, 0, Some(tap), 0)
            .is_err()
    );
    assert!(tracker.step(&[0; 1024], [32, 1], 0, 0, None, 0).is_ok());
    assert!(tracker.step(&[0; 1024], [32, 1], 0, 1, None, 0).is_err());
}

/// 30 minutes of frame timestamps, with injected Android status codes. This
/// exercises all quality levels without heating a phone or waiting in real time.
#[test]
fn simulated_thermal_cycle() {
    let mut policy = Adaptive::default();
    let mut tracker = Tracker::new([120, 80]).unwrap();
    let mut image = [0u8; 120 * 80];
    let mut changes = vec![];
    let mut max_error = [0f32; 3];
    for frame in 0..54_000 {
        let pts = frame * 1_000_000 / 30;
        let x = 24 + (frame % 60 - 30_i64).unsigned_abs() as usize;
        image.fill(0);
        for j in 20..60 {
            for i in 0..36 {
                image[j * 120 + x + i] = 40 + ((i / 6 + j / 6) % 2) as u8 * 200;
            }
        }
        let tap = (frame == 0).then_some(Tap {
            pts_us: pts,
            box_xywh: [x as f32 / 120., 0.25, 0.3, 0.5],
        });
        let q = policy.quality;
        let sample = tracker
            .step(&image, [120, 1], pts, frame as u64, tap, q)
            .unwrap();
        assert_eq!(sample.state, State::Tracked, "frame {frame}");
        let delta = (sample.box_xywh[0] * 120. - x as f32).abs();
        max_error[q as usize] = max_error[q as usize].max(delta);
        let thermal = match frame {
            18_000..36_000 => 3,
            36_000..39_000 => 2,
            _ => 0,
        };
        if let Some(reason) = policy.observe(1000, thermal) {
            changes.push((frame, policy.quality, reason));
        }
    }
    assert_eq!(
        changes,
        [
            (18014, 1, "thermal"),
            (18029, 2, "thermal"),
            (39149, 1, "stable"),
            (39299, 0, "stable")
        ]
    );
    println!("max horizontal error by level (px) {max_error:?}");
    assert!(max_error.into_iter().all(|err| err < 3.));
}
