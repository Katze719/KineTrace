use anyhow::{Context, Result, ensure};
use kinetrace_runtime::{camera::Camera, read_track};
use std::{
    fs::File,
    io::{BufReader, BufWriter, Write},
    path::{Path, PathBuf},
    process::Command,
};

pub struct Video {
    pub size: [u32; 2],
    pub rotation: i32,
    pub pts: Vec<i64>,
    pub origin: i64,
    pub audio: Option<String>,
    pub audio_offset: Option<i64>,
}
pub fn probe(path: &Path) -> Result<Video> {
    let out = Command::new("ffprobe")
        .args([
            "-v",
            "error",
            "-show_entries",
            "stream=codec_type,codec_name,width,height,start_time:stream_side_data=rotation",
            "-of",
            "json",
            "-i",
        ])
        .arg(path)
        .output()
        .context("ffprobe")?;
    ensure!(
        out.status.success(),
        "{}",
        String::from_utf8_lossy(&out.stderr)
    );
    let json: serde_json::Value = serde_json::from_slice(&out.stdout)?;
    let streams = json["streams"].as_array().context("missing streams")?;
    let videos: Vec<_> = streams
        .iter()
        .filter(|s| s["codec_type"] == "video")
        .collect();
    ensure!(videos.len() == 1, "expected one video stream");
    let v = videos[0];
    let rotation = (-v["side_data_list"]
        .as_array()
        .and_then(|a| a.iter().find_map(|s| s["rotation"].as_i64()))
        .unwrap_or(0) as i32)
        .rem_euclid(360);
    ensure!(rotation % 90 == 0, "unsupported orientation");
    let mut size = [
        v["width"].as_u64().unwrap_or(0) as u32,
        v["height"].as_u64().unwrap_or(0) as u32,
    ];
    ensure!(
        size.iter().all(|n| (16..=16384).contains(n)),
        "invalid dimensions"
    );
    if rotation % 180 != 0 {
        size.swap(0, 1);
    }
    // Keep only integer PTS. A half-hour recording has 54k frames, plus audio.
    let timing = Command::new("ffprobe")
        .args([
            "-v",
            "error",
            "-select_streams",
            "v:0",
            "-show_entries",
            "frame=best_effort_timestamp_time",
            "-of",
            "compact=nk=0:p=0",
            "-i",
        ])
        .arg(path)
        .output()?;
    ensure!(
        timing.status.success(),
        "{}",
        String::from_utf8_lossy(&timing.stderr)
    );
    let mut pts = vec![];
    for line in std::str::from_utf8(&timing.stdout)?.lines() {
        if let Some(raw) = line.strip_prefix("best_effort_timestamp_time=") {
            let t = raw
                .split('|')
                .next()
                .unwrap()
                .parse::<f64>()
                .context("missing PTS")?;
            ensure!(t.is_finite() && t.abs() < 1e10, "invalid PTS");
            pts.push((t * 1e6).round() as i64);
        }
    }
    let origin = *pts.first().context("empty video")?;
    ensure!(pts.windows(2).all(|p| p[0] < p[1]), "non-monotonic PTS");
    for t in &mut pts {
        *t -= origin;
    }
    let audio_stream = streams.iter().find(|s| s["codec_type"] == "audio");
    let audio_offset = audio_stream
        .and_then(|s| s["start_time"].as_str())
        .and_then(|s| s.parse::<f64>().ok())
        .map(|t| (t * 1e6).round() as i64 - origin);
    let audio = audio_stream
        .and_then(|s| s["codec_name"].as_str())
        .map(str::to_owned);
    Ok(Video {
        size,
        rotation,
        pts,
        origin,
        audio,
        audio_offset,
    })
}

#[derive(clap::Args)]
pub struct Export {
    video: PathBuf,
    track: PathBuf,
    output: PathBuf,
    /// Window in upright source pixels. Default two thirds of each dimension.
    #[arg(long,value_parser=crate::dimensions)]
    crop: Option<[u32; 2]>,
    #[arg(long,value_parser=crate::dimensions)]
    scale: Option<[u32; 2]>,
    #[arg(long, default_value_t = 0.1)]
    dead_zone: f32,
    #[arg(long,default_value_t=0,value_parser=clap::value_parser!(i64).range(0..=250))]
    lookahead_ms: i64,
    #[arg(long)]
    path_csv: Option<PathBuf>,
}

impl Export {
    pub fn run(self) -> Result<()> {
        ensure!(!self.output.exists(), "choose a new output file");
        let (header, samples) = read_track(BufReader::new(File::open(self.track)?))?;
        let video = probe(&self.video)?;
        ensure!(
            header.source == video.size && header.rotation_cw == video.rotation,
            "track and source geometry differ"
        );
        let crop = self.crop.unwrap_or_else(|| video.size.map(|n| n / 3 * 2));
        let [w, h] = crop;
        let [ow, oh] = self.scale.unwrap_or(crop);
        let mut camera = Camera::new(video.size, crop, self.dead_zone)?;
        let temp = tempfile::Builder::new()
            .suffix(".mp4")
            .tempfile_in(self.output.parent().unwrap())?;
        let mut commands = tempfile::NamedTempFile::new()?;
        let mut csv = self
            .path_csv
            .map(File::create_new)
            .transpose()?
            .map(BufWriter::new);
        if let Some(writer) = csv.as_mut() {
            writeln!(writer, "pts_us,x,y,width,height")?;
        }
        // Place changes between consecutive timestamps to tolerate rational timebase rounding.
        let mut previous = 0;
        for &t in &video.pts {
            let rect = camera.at(&samples, t, self.lookahead_ms * 1000);
            let [x, y] = std::array::from_fn(|i| {
                ((rect[i] * video.size[i] as f32).round() as u32).min(video.size[i] - crop[i])
            });
            writeln!(
                commands,
                "{:.6} crop x {x}, crop y {y};",
                (previous + t) as f64 / 2e6
            )?;
            previous = t;
            if let Some(writer) = csv.as_mut() {
                writeln!(writer, "{t},{x},{y},{w},{h}")?;
            }
        }
        commands.flush()?;
        if let Some(writer) = csv.as_mut() {
            writer.flush()?;
        }
        let audio = match video.audio.as_deref() {
            Some("aac" | "mp3" | "alac" | "ac3" | "opus") | None => "copy",
            _ => "aac",
        };
        // A microphone may start before the first video frame. Retain the
        // pre-roll and move both streams to the same zero rather than trimming it.
        let delay = -video.audio_offset.unwrap_or(0).min(0);
        let filter = format!(
            "setpts=PTS-STARTPTS,sendcmd=f={},crop=w={w}:h={h}:exact=1,scale={ow}:{oh},setsar=1,setpts=PTS+round({delay}/1000000/TB)",
            commands.path().display()
        );
        let status = Command::new("ffmpeg")
            .args([
                "-nostdin",
                "-v",
                "error",
                "-y",
                "-copyts",
                "-itsoffset",
                &format!("{:.6}", (delay - video.origin) as f64 / 1e6),
                "-i",
            ])
            .arg(self.video)
            .args([
                "-map",
                "0:v:0",
                "-map",
                "0:a:0?",
                "-vf",
                &filter,
                "-fps_mode",
                "passthrough",
                "-enc_time_base",
                "demux",
                "-c:v",
                "libx264",
                "-preset",
                "veryfast",
                "-crf",
                "18",
                "-pix_fmt",
                "yuv420p",
                "-c:a",
                audio,
                "-movie_timescale",
                "1000000",
                "-movflags",
                "+faststart",
            ])
            .arg(temp.path())
            .status()?;
        ensure!(status.success(), "ffmpeg export failed");
        let rendered = probe(temp.path())?;
        ensure!(
            rendered.size == [ow, oh]
                && rendered.pts.len() == video.pts.len()
                && rendered
                    .pts
                    .iter()
                    .zip(&video.pts)
                    .all(|(a, b)| (a - b).abs() <= 100)
                && rendered.audio.is_some() == video.audio.is_some()
                && (audio != "copy"
                    || video.audio_offset.is_none_or(|t| rendered
                        .audio_offset
                        .is_some_and(|r| (r - t).abs() <= 1000))),
            "render validation failed"
        );
        temp.persist_noclobber(self.output)?;
        Ok(())
    }
}
