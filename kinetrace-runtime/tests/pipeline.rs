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
        motion: None,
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

#[test]
fn keep_rotating_subject_inside_mobile_crop() {
    for size in [[848, 480], [480, 480]] {
        let mut camera = Camera::new([1280, 720], size, 0.1).unwrap().fit_subject();
        let mut prev = None;
        for (i, b) in [
            [0.52, 0., 0.15, 0.81],
            [0.42, 0.1, 0.22, 0.75],
            [0.21, 0.3, 0.51, 0.36],
            [0.61, 0.45, 0.36, 0.25],
        ]
        .into_iter()
        .enumerate()
        {
            let mut s = subject(i as i64 * 33333, 0.5);
            s.box_xywh = b;
            let crop = camera.update(s.pts_us, Some(s));
            assert!(
                (crop[2] * 1280.0 / (crop[3] * 720.0) - size[0] as f32 / size[1] as f32).abs()
                    < 0.0001
            );
            for k in 0..2 {
                assert!(crop[k] >= -0.0001 && crop[k] + crop[k + 2] <= 1.0001);
                assert!(
                    crop[k] <= b[k] + 0.0001 && crop[k] + crop[k + 2] + 0.0001 >= b[k] + b[k + 2]
                );
            }
            if let Some(height) = prev {
                assert!(crop[3] >= height - 0.025);
            }
            prev = Some(crop[3]);
        }
        let hold = camera.update(150000, None);
        assert_eq!(camera.update(400000, None), hold);
    }
}

#[test]
fn stabilization_uses_the_selected_reference() {
    use kinetrace_runtime::stabilization::*;
    let new = |mode| Stabilizer::new([1920, 1080], [1280, 720], mode | (100 << 8)).unwrap();
    let mut scene = new(PAN | ZOOM | CAMERA_ROLL);
    let mut object = new(FOLLOW | SUBJECT_ROLL);
    let mut plain = new(0);
    let mut a = subject(0, 0.5);
    a.motion = Some([0., 0., 0., 0., 0.4]);
    scene.update(0, Some(a));
    object.update(0, Some(a));
    let mut b = subject(33333, 0.5);
    b.motion = Some([0.025, -0.01, 0.08, 0.03, 0.12]);
    let frame = scene.update(b.pts_us, Some(b));
    assert!((frame[0] + frame[2] * 0.5 - 0.525).abs() < 0.003);
    assert!((frame[1] + frame[3] * 0.5 - 0.49).abs() < 0.003);
    assert!((frame[4] - 0.08).abs() < 0.006);
    assert!(frame[2] > 0.68);
    assert!((object.update(b.pts_us, Some(b))[4] + 0.28).abs() < 0.0001);
    assert_eq!(plain.update(b.pts_us, Some(b)), [0., 0., 1., 1., 0.]);
    let mid = interpolate(&[a, b], 16667).unwrap().motion.unwrap();
    assert!((mid[4] - 0.26).abs() < 0.001);
    b.track_id += 1;
    assert_eq!(interpolate(&[a, b], 16667).unwrap().motion.unwrap()[4], 0.4);
    assert_eq!(object.update(66666, Some(b))[4], 0.);
    assert_eq!(scene.update(900000, Some(b))[4], 0.);
}

#[test]
fn rotated_corners_remain_inside_source() {
    use kinetrace_runtime::stabilization::*;
    for (width, height) in [(1920, 1080), (1080, 1920)] {
        for crop in [[720, 720], [width / 3 * 2, height / 3 * 2]] {
            let mut stab =
                Stabilizer::new([width, height], crop, SUBJECT_ROLL | FIT | FOLLOW).unwrap();
            let aspect = width as f32 / height as f32;
            for i in 0..=360 {
                let t = i * 33333;
                let mut sample = subject(t, 0.9);
                let angle = (i as f32).to_radians();
                sample.motion = Some([0., 0., 0., 0., angle]);
                let [x, y, w, h, roll] = stab.update(t, Some(sample));
                assert!((angle - roll).abs() < 0.001);
                for dx in [-w / 2., w / 2.] {
                    for dy in [-h / 2., h / 2.] {
                        let u = x + w / 2. + dx * roll.cos() - dy * roll.sin() / aspect;
                        let v = y + h / 2. + dy * roll.cos() + dx * roll.sin() * aspect;
                        assert!(
                            (-0.00001..=1.00001).contains(&u) && (-0.00001..=1.00001).contains(&v)
                        );
                    }
                }
            }
        }
    }
}

#[test]
fn start_frame_holds_with_no_target_and_rebases_for_next_clip() {
    use kinetrace_runtime::stabilization::*;
    let lock = || {
        Stabilizer::new(
            [1920, 1080],
            [1280, 720],
            START_FRAME | FOLLOW | SUBJECT_ROLL,
        )
        .unwrap()
    };
    let mut stab = lock();
    let mut s = subject(0, 0.2);
    s.state = State::Idle;
    s.track_id = 0;
    s.box_xywh = [0.; 4];
    s.motion = Some([0.3, -0.1, 0.4, 0., 0.]);
    let first = stab.update(0, Some(s));
    assert!((first[2] - 2. / 3.).abs() < 1e-5);
    assert!((first[0] + first[2] / 2. - 0.5).abs() < 1e-5);
    s.motion = Some([0.38, -0.12, 0.47, 1.04f32.ln(), 0.]);
    let held = stab.update(33333, Some(s));
    assert!((held[0] + held[2] / 2. - 0.58).abs() < 1e-5);
    assert!((held[1] + held[3] / 2. - 0.48).abs() < 1e-5);
    assert!((held[2] - 1.04 * first[2]).abs() < 1e-5);
    assert!((held[4] - 0.07).abs() < 1e-5);
    for n in 2..180 {
        assert_eq!(stab.update(n * 33333, Some(s)), held);
    }
    assert_eq!(stab.update(6100000, None), held);
    assert_eq!(stab.update(7000000, Some(s)), held);
    assert_eq!(lock().update(0, Some(s)), first);
}

#[test]
fn start_frame_composes_roll_and_pan_and_returns_from_crop_limit() {
    use kinetrace_runtime::stabilization::*;
    let mut stab = Stabilizer::new([1600, 900], [1000, 562], START_FRAME).unwrap();
    let mut s = subject(0, 0.9);
    s.motion = Some([0.; 5]);
    let initial = stab.update(0, Some(s));
    let frame = |stab: &mut Stabilizer, n: i64, x, roll| {
        let mut s = s;
        s.motion = Some([x, 0., roll, 0., 0.]);
        stab.update(n * 33333, Some(s))
    };
    frame(&mut stab, 1, 0.1, 0.);
    let rotated = frame(&mut stab, 2, 0.1, 0.2);
    assert!((rotated[1] + rotated[3] / 2. - 0.5 - 0.1 * 0.2f32.sin() * 1600. / 900.).abs() < 1e-5);
    let far = frame(&mut stab, 3, 0.45, 0.);
    assert!(far[0] + far[2] <= 1.00001 && far[2] >= initial[2] * 0.79);
    let back = frame(&mut stab, 4, 0., 0.);
    assert!(initial.iter().zip(back).all(|(a, b)| (a - b).abs() < 1e-5));
}

#[test]
fn start_frame_export_matches_preview_when_encoder_skips_and_inserts_frames() {
    use kinetrace_runtime::stabilization::*;
    let lock = || Stabilizer::new([1920, 1080], [1280, 720], START_FRAME).unwrap();
    let mut preview = lock();
    let mut frames = vec![];
    let mut expected = vec![];
    for (t, x, roll) in [
        (0, 0., 0.),
        (33333, 0.07, 0.),
        (66666, 0.07, 0.12),
        (99999, 0.10, 0.18),
    ] {
        let mut s = subject(t, 0.5);
        s.state = State::Idle;
        s.motion = Some([x, 0., roll, 0., 0.]);
        frames.push(s);
        expected.push(preview.update(t, Some(s)));
    }
    let export: Vec<_> = lock()
        .path(&frames, &[0, 66666, 80000, 90000, 99999])
        .collect();
    assert_eq!(export[0], expected[0]);
    assert_eq!(export[1], expected[2]);
    assert_eq!(export[4], expected[3]);
    assert!(export[2][4] > 0.12 && export[2][4] < export[3][4] && export[3][4] < 0.18);
}

#[test]
fn cinematic_lock_eases_and_respects_output_anchor() {
    use kinetrace_runtime::stabilization::*;
    let options = CINEMATIC | (100 << 8) | (40 << 16) | (60 << 24);
    let mut lock = Stabilizer::new([1920, 1080], [1280, 720], options).unwrap();
    let mut a = subject(0, 0.5);
    a.motion = Some([0., 0., 0., 0., 0.4]);
    assert_eq!(lock.update(0, Some(a)), [0., 0., 1., 1., 0.]);
    let halfway = lock.update(225000, Some(a));
    assert!((halfway[2] - 5. / 6.).abs() < 1e-5);
    let mut b = a;
    b.box_xywh = [0.46, 0.46, 0.08, 0.08];
    b.motion = Some([0., 0., 0., 0., 0.5]);
    let [x, y, w, h, angle] = lock.update(500000, Some(b));
    assert!((w - 0.8 * 2. / 3.).abs() < 1e-5 && (angle - 0.1).abs() < 1e-5);
    let (sin, cos) = angle.sin_cos();
    let dx = 0.5 - x - w / 2.;
    let dy = 0.5 - y - h / 2.;
    assert!((0.5 + (dx * cos + dy * sin * 9. / 16.) / w - 0.4).abs() < 1e-5);
    assert!((0.5 + (dy * cos - dx * sin * 16. / 9.) / h - 0.6).abs() < 1e-5);
    for i in 0..100 {
        b.box_xywh[0] = 0.92;
        b.motion.as_mut().unwrap()[4] = i as f32 * 0.07;
        let [x, y, w, h, angle] = lock.update(600000 + i * 33333, Some(b));
        let (s, c) = angle.sin_cos();
        for u in [-w / 2., w / 2.] {
            for v in [-h / 2., h / 2.] {
                assert!((-1e-5..=1.00001).contains(&(x + w / 2. + u * c - v * s * 9. / 16.)));
                assert!((-1e-5..=1.00001).contains(&(y + h / 2. + v * c + u * s * 16. / 9.)));
            }
        }
    }
    b.track_id += 1;
    assert_eq!(lock.update(5000000, Some(b)), [0., 0., 1., 1., 0.]);
}
