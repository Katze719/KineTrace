use criterion::{Criterion, criterion_group, criterion_main};
use kinetrace_runtime::{Tap, Tracker, preprocess, runtime::Pool};
use std::hint::black_box;

fn bench(c: &mut Criterion) {
    let frame: Vec<u8> = (0..1280 * 720u32)
        .map(|i| i.wrapping_mul(2654435761).rotate_right(13) as u8)
        .collect();
    let mut small = vec![0; 640 * 360];
    c.bench_function("resize_y_720p_to_360p", |b| {
        b.iter(|| {
            preprocess(
                black_box(&frame),
                [1280, 720],
                black_box(&mut small),
                [640, 360],
            );
        })
    });
    let pool = Pool::new(3, || vec![0u8; 640 * 360]);
    let tx = pool.recycler();
    c.bench_function("recycle_360p", |b| {
        b.iter(|| tx.send(black_box(pool.try_take().unwrap())).unwrap())
    });
    let mut trackers: Vec<_> = (0..10)
        .map(|i| {
            let mut tracker = Tracker::new([640, 360]).unwrap();
            tracker
                .step(
                    &small,
                    [640, 1],
                    0,
                    0,
                    Some(Tap {
                        pts_us: 0,
                        box_xywh: [0.05 + 0.08 * i as f32, 0.4, 0.1, 0.15],
                    }),
                    0,
                )
                .unwrap();
            tracker
        })
        .collect();
    let mut n = 0;
    c.bench_function("track_10_regions_360p", |b| {
        b.iter(|| {
            n += 1;
            for tracker in &mut trackers {
                black_box(
                    tracker
                        .step(&small, [640, 1], n * 33333, n as u64, None, 0)
                        .unwrap(),
                );
            }
        })
    });
}
criterion_group!(benches, bench);
criterion_main!(benches);
