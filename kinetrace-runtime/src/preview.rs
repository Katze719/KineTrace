use crate::media::probe;
use anyhow::{Context, Result, ensure};
use kinetrace_runtime::{Tap, Tracker, camera::Camera, read_track, runtime::percentiles};
use std::{
    fs::File,
    io::{BufReader, Read, Write},
    path::PathBuf,
    process::{Child, Command, Stdio},
    time::Instant,
};

#[derive(clap::Args)]
pub struct Preview {
    /// Video file, or explicit V4L2 device when using --live-size.
    input: PathBuf,
    #[arg(long, conflicts_with = "live_size")]
    track: Option<PathBuf>,
    #[arg(long,value_parser=crate::dimensions)]
    crop: Option<[u32; 2]>,
    #[arg(long,value_parser=crate::dimensions)]
    live_size: Option<[u32; 2]>,
    /// Normalized center of the initial region, e.g. --tap 0.4,0.6
    #[arg(long,value_delimiter=',',num_args=1..=2,conflicts_with="track")]
    tap: Vec<f32>,
    /// Show the thresholded absolute frame difference.
    #[arg(long)]
    difference: Option<u8>,
    #[arg(long)]
    frames: Option<usize>,
    /// Write packed grayscale output to a new file instead of opening ffplay.
    #[arg(long)]
    dump: Option<PathBuf>,
    /// Encode the moving window as a silent, constant-rate YUV420 stream.
    #[arg(long,conflicts_with_all=["dump","difference"])]
    encode: Option<PathBuf>,
    #[cfg(feature = "vulkan")]
    #[arg(long)]
    vulkan: bool,
    /// Use the measured full-frame difference backend.
    #[cfg(feature = "vulkan")]
    #[arg(long,requires="difference",conflicts_with_all=["vulkan","crop","track","tap"])]
    calibration: Option<PathBuf>,
}

struct Process(Child);
impl Drop for Process {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

fn cpu(
    frame: &[u8],
    prior: &[u8],
    stride: usize,
    xy: [u32; 2],
    width: usize,
    threshold: Option<u8>,
    out: &mut [u8],
) {
    for (j, row) in out.chunks_exact_mut(width).enumerate() {
        let offset = (xy[1] as usize + j) * stride + xy[0] as usize;
        let src = &frame[offset..offset + width];
        if let Some(t) = threshold {
            for (i, p) in row.iter_mut().enumerate() {
                *p = if src[i].abs_diff(prior[offset + i]) > t {
                    255
                } else {
                    0
                };
            }
        } else {
            row.copy_from_slice(src);
        }
    }
}

impl Preview {
    pub fn run(self) -> Result<()> {
        let mut decode = Command::new("ffmpeg");
        decode.args(["-nostdin", "-v", "error"]);
        let (size, pts, rotation) = if let Some([w, h]) = self.live_size {
            ensure!(
                self.input.starts_with("/dev") && w <= 4096 && h <= 4096,
                "live input must be a V4L2 device"
            );
            decode.args(["-f", "v4l2", "-video_size", &format!("{w}x{h}")]);
            ([w, h], Vec::new(), 0)
        } else {
            ensure!(self.input.is_file(), "use --live-size to open a camera");
            let video = probe(&self.input)?;
            (video.size, video.pts, video.rotation)
        };
        let track = if let Some(path) = self.track {
            let (header, samples) = read_track(BufReader::new(File::open(path)?))?;
            ensure!(
                header.source == size && header.rotation_cw == rotation,
                "wrong track geometry"
            );
            Some(samples)
        } else {
            None
        };
        let crop = self.crop.unwrap_or_else(|| {
            if track.is_none() && self.tap.is_empty() {
                size
            } else {
                size.map(|n| n / 3 * 2)
            }
        });
        let mut camera = Camera::new(size, crop, 0.1)?;
        let mut tracker = if self.tap.is_empty() {
            None
        } else {
            ensure!(
                self.tap.len() == 2 && self.tap.iter().all(|n| (0.0..=1.0).contains(n)),
                "expected --tap x,y"
            );
            Some(Tracker::new(size)?)
        };
        #[cfg(feature = "vulkan")]
        let use_gpu = if let Some(path) = self.calibration {
            let config = crate::calibration::Calibration::read(&path, size)?;
            let mode = config
                .difference
                .context("no GPU comparison in calibration")?
                .backend;
            ensure!(
                matches!(mode.as_str(), "vulkan" | "cpu"),
                "unknown preview backend"
            );
            eprintln!("calibrated difference backend: {mode}");
            mode == "vulkan"
        } else {
            self.vulkan
        };
        #[cfg(feature = "vulkan")]
        let mut gpu = if use_gpu {
            Some(crate::gpu::Gpu::new(size, crop)?)
        } else {
            None
        };
        let [w, h] = crop;
        let mut player = None;
        let fps = if pts.len() > 1 {
            1e6 * (pts.len() - 1) as f64 / *pts.last().unwrap() as f64
        } else {
            30.
        };
        let encode = self.encode.is_some();
        let pixels = if encode { "yuv420p" } else { "gray" };
        let mut staged = None;
        let mut sink: Box<dyn Write> = if let Some(file) = self.dump {
            Box::new(File::create_new(file)?)
        } else if let Some(path) = &self.encode {
            ensure!(!path.exists(), "choose a new output file");
            ensure!(
                size.into_iter().chain(crop).all(|n| n % 2 == 0),
                "YUV420 needs even dimensions"
            );
            if pts.len() > 1 {
                ensure!(
                    pts.windows(2)
                        .all(|p| ((p[1] - p[0]) as f64 - 1e6 / fps).abs() < 2.),
                    "use export for variable-rate clips"
                );
            }
            ensure!(
                self.live_size.is_none() || self.frames.is_some(),
                "specify --frames to bound live recording"
            );
            let file = tempfile::Builder::new()
                .suffix(".mp4")
                .tempfile_in(path.parent().unwrap())?;
            let mut child = Process(
                Command::new("ffmpeg")
                    .args([
                        "-nostdin",
                        "-v",
                        "error",
                        "-y",
                        "-f",
                        "rawvideo",
                        "-pix_fmt",
                        pixels,
                        "-video_size",
                        &format!("{w}x{h}"),
                        "-framerate",
                        &fps.to_string(),
                        "-i",
                        "pipe:0",
                        "-c:v",
                        "libx264",
                        "-preset",
                        "veryfast",
                        "-crf",
                        "18",
                        "-movflags",
                        "+faststart",
                    ])
                    .arg(file.path())
                    .stdin(Stdio::piped())
                    .spawn()?,
            );
            let input = child.0.stdin.take().unwrap();
            player = Some(child);
            staged = Some(file);
            Box::new(input)
        } else {
            let mut child = Process(
                Command::new("ffplay")
                    .args([
                        "-v",
                        "error",
                        "-autoexit",
                        "-f",
                        "rawvideo",
                        "-pixel_format",
                        "gray",
                        "-video_size",
                        &format!("{w}x{h}"),
                        "-framerate",
                        &fps.to_string(),
                        "-i",
                        "pipe:0",
                    ])
                    .stdin(Stdio::piped())
                    .spawn()
                    .context("ffplay")?,
            );
            let input = child.0.stdin.take().unwrap();
            player = Some(child);
            Box::new(input)
        };
        let mut decoder = Process(
            decode
                .arg("-i")
                .arg(&self.input)
                .args([
                    "-map",
                    "0:v:0",
                    "-fps_mode",
                    "passthrough",
                    "-f",
                    "rawvideo",
                    "-pix_fmt",
                    pixels,
                    "pipe:1",
                ])
                .stdout(Stdio::piped())
                .spawn()?,
        );
        let mut frame = vec![0; (size[0] * size[1]) as usize];
        let mut prior = vec![0; frame.len()];
        let mut out = vec![0; (w * h) as usize];
        let mut chroma = vec![0; if encode { frame.len() / 2 } else { 0 }];
        let mut cropped_chroma = vec![0; if encode { out.len() / 2 } else { 0 }];
        let mut costs = Vec::with_capacity(4096);
        let origin = Instant::now();
        let count = self.frames.unwrap_or(usize::MAX).min(if pts.is_empty() {
            usize::MAX
        } else {
            pts.len()
        });
        for id in 0..count {
            let pipe = decoder.0.stdout.as_mut().unwrap();
            pipe.read_exact(&mut frame)?;
            pipe.read_exact(&mut chroma)?;
            let time = pts
                .get(id)
                .copied()
                .unwrap_or_else(|| origin.elapsed().as_micros() as i64);
            let rect = if let Some(tracker) = &mut tracker {
                let selection = (id == 0).then(|| Tap {
                    pts_us: time,
                    box_xywh: [
                        (self.tap[0] - 0.055).clamp(0., 0.89),
                        (self.tap[1] - 0.07).clamp(0., 0.86),
                        0.11,
                        0.14,
                    ],
                });
                camera.update(
                    time,
                    Some(tracker.step(
                        &frame,
                        [size[0] as usize, 1],
                        time,
                        id as u64,
                        selection,
                        0,
                    )?),
                )
            } else {
                camera.at(track.as_deref().unwrap_or_default(), time, 0)
            };
            let mut xy = std::array::from_fn(|i| {
                ((rect[i] * size[i] as f32).round() as u32).min(size[i] - crop[i])
            });
            let start = Instant::now();
            if encode {
                xy = xy.map(|n| n / 2 * 2);
                for (src, dst) in chroma
                    .chunks_exact(frame.len() / 4)
                    .zip(cropped_chroma.chunks_exact_mut(out.len() / 4))
                {
                    cpu(
                        src,
                        &[],
                        size[0] as usize / 2,
                        xy.map(|n| n / 2),
                        w as usize / 2,
                        None,
                        dst,
                    );
                }
            }
            let process = || {
                cpu(
                    &frame,
                    &prior,
                    size[0] as usize,
                    xy,
                    w as usize,
                    self.difference,
                    &mut out,
                )
            };
            #[cfg(feature = "vulkan")]
            if let Some(compute) = &mut gpu {
                compute.process(&frame, &prior, xy, self.difference, &mut out)?;
            } else {
                let mut process = process;
                process();
            }
            #[cfg(not(feature = "vulkan"))]
            {
                let mut process = process;
                process();
            }
            let cost = start.elapsed().as_nanos() as u64;
            if id >= 5 {
                if costs.len() < 4096 {
                    costs.push(cost);
                } else {
                    costs[id % 4096] = cost;
                }
            }
            if let Err(e) = sink.write_all(&out) {
                if !encode && player.is_some() && e.kind() == std::io::ErrorKind::BrokenPipe {
                    break;
                }
                return Err(e.into());
            }
            sink.write_all(&cropped_chroma)?;
            std::mem::swap(&mut frame, &mut prior);
        }
        sink.flush()?;
        drop(sink);
        if let Some(mut player) = player {
            ensure!(player.0.wait()?.success(), "output process failed");
        }
        if let Some(file) = staged {
            let video = probe(file.path())?;
            ensure!(
                video.pts.len() == count && video.size == crop,
                "incomplete stream"
            );
            file.persist_noclobber(self.encode.unwrap())?;
        }
        if !costs.is_empty() {
            eprintln!("crop/diff ns [p50,p95,p99]={:?}", percentiles(&mut costs));
        }
        Ok(())
    }
}
