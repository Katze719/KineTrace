// Private, unlinked sidecar for one recording. Android hands ownership of
// the descriptor to Rust. All access is sequential, including during export.
use std::{
    fs::File,
    io::{self, BufReader, BufWriter, Read, Seek, Write},
    os::fd::FromRawFd,
    slice,
};

const POSE: usize = 25 * size_of::<f32>();
const NONE: u8 = 0;
const REPEAT: u8 = 1;
const RUNS: u8 = 2;
const RAW: u8 = 3;

// Preserve all alpha values. Test eight equal bytes at once for long runs
// of foreground/background. Bound the scratch space for noisy masks.
fn encode(mut pixels: &[u8], packed: &mut Vec<u8>) -> bool {
    packed.clear();
    let limit = pixels.len();
    while let Some(&v) = pixels.first() {
        let run = &pixels[..pixels.len().min(u16::MAX as usize)];
        let mut n = 1;
        while n + 8 <= run.len() && run[n..n + 8] == [v; 8] {
            n += 8;
        }
        while n < run.len() && run[n] == v {
            n += 1;
        }
        if packed.len() + 3 >= limit {
            return false;
        }
        packed.extend_from_slice(&(n as u16).to_le_bytes());
        packed.push(v);
        pixels = &pixels[n..];
    }
    true
}

fn decode(bytes: &[u8], mut dst: &mut [u8]) -> io::Result<()> {
    for chunk in bytes.chunks_exact(3) {
        let n = u16::from_le_bytes([chunk[0], chunk[1]]) as usize;
        if n == 0 || n > dst.len() {
            return Err(io::ErrorKind::InvalidData.into());
        }
        dst[..n].fill(chunk[2]);
        dst = &mut dst[n..];
    }
    if !dst.is_empty() || bytes.len() % 3 != 0 {
        return Err(io::ErrorKind::InvalidData.into());
    }
    Ok(())
}

pub struct Recording {
    writer: Option<BufWriter<File>>,
    reader: Option<BufReader<File>>,
    scratch: Vec<u8>,
    size: usize,
}

impl Recording {
    fn append(&mut self, time: i64, pose: &[u8; POSE], tag: u8, pixels: &[u8]) -> io::Result<()> {
        let out = self.writer.as_mut().ok_or(io::ErrorKind::BrokenPipe)?;
        out.write_all(&time.to_le_bytes())?;
        out.write_all(pose)?;
        if tag != RUNS {
            return out.write_all(&[tag]);
        }
        if encode(pixels, &mut self.scratch) {
            out.write_all(&[RUNS])?;
            out.write_all(&(self.scratch.len() as u32).to_le_bytes())?;
            out.write_all(&self.scratch)
        } else {
            out.write_all(&[RAW])?;
            out.write_all(pixels)
        }
    }

    fn finish(&mut self) -> io::Result<i64> {
        let mut out = self.writer.take().ok_or(io::ErrorKind::BrokenPipe)?;
        out.write_all(&i64::MAX.to_le_bytes())?;
        let mut file = out.into_inner().map_err(|e| e.into_error())?;
        file.rewind()?;
        let mut input = BufReader::new(file);
        let mut stamp = [0; 8];
        input.read_exact(&mut stamp)?;
        self.reader = Some(input);
        Ok(i64::from_le_bytes(stamp))
    }

    fn read(&mut self, pose: &mut [u8; POSE], pixels: &mut [u8]) -> io::Result<(i64, u8)> {
        let input = self.reader.as_mut().ok_or(io::ErrorKind::BrokenPipe)?;
        input.read_exact(pose)?;
        let mut tag = [0];
        input.read_exact(&mut tag)?;
        match tag[0] {
            NONE | REPEAT => (),
            RUNS => {
                let mut len = [0; 4];
                input.read_exact(&mut len)?;
                let n = u32::from_le_bytes(len) as usize;
                if n > pixels.len() {
                    return Err(io::ErrorKind::InvalidData.into());
                }
                self.scratch.resize(n, 0);
                input.read_exact(&mut self.scratch)?;
                decode(&self.scratch, pixels)?;
            }
            RAW if !pixels.is_empty() => input.read_exact(pixels)?,
            _ => return Err(io::ErrorKind::InvalidData.into()),
        }
        let mut stamp = [0; 8];
        input.read_exact(&mut stamp)?;
        Ok((i64::from_le_bytes(stamp), tag[0]))
    }
}

// JNI checks the 25 floats and Android bitmap byte count before entering.
// The non-null handle is exclusive until release. No pixel pointer escapes.
#[unsafe(no_mangle)]
unsafe extern "C" fn effects_create(fd: i32, size: usize) -> *mut Recording {
    let file = unsafe { File::from_raw_fd(fd) };
    Box::into_raw(Box::new(Recording {
        writer: Some(BufWriter::new(file)),
        reader: None,
        scratch: Vec::new(),
        size,
    }))
}
#[unsafe(no_mangle)]
unsafe extern "C" fn effects_append(
    r: &mut Recording,
    time: i64,
    pose: &[u8; POSE],
    tag: u8,
    pixels: *const u8,
    size: usize,
) -> bool {
    let data = if tag == RUNS {
        if size != r.size || pixels.is_null() {
            return false;
        }
        unsafe { slice::from_raw_parts(pixels, size) }
    } else {
        &[]
    };
    r.append(time, pose, tag, data).is_ok()
}
#[unsafe(no_mangle)]
extern "C" fn effects_finish(r: &mut Recording) -> i64 {
    r.finish().unwrap_or(-1)
}
#[unsafe(no_mangle)]
unsafe extern "C" fn effects_read(
    r: &mut Recording,
    pose: &mut [u8; POSE],
    pixels: *mut u8,
    size: usize,
    tag: &mut u8,
) -> i64 {
    let dst = if pixels.is_null() {
        &mut [][..]
    } else {
        if size != r.size {
            return -1;
        }
        unsafe { slice::from_raw_parts_mut(pixels, size) }
    };
    match r.read(pose, dst) {
        Ok((next, mode)) => {
            *tag = mode;
            next
        }
        Err(_) => -1,
    }
}
#[unsafe(no_mangle)]
unsafe extern "C" fn effects_drop(r: *mut Recording) {
    drop(unsafe { Box::from_raw(r) });
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn runs_and_corrupt_lengths() {
        let mut data = vec![0; 230400];
        data[5..10].fill(42);
        data[100..155555].fill(255);
        let mut bytes = Vec::new();
        assert!(encode(&data, &mut bytes));
        let mut decoded = vec![0; data.len()];
        decode(&bytes, &mut decoded).unwrap();
        assert_eq!(decoded, data);
        assert!(decode(&bytes[1..], &mut decoded).is_err());
        assert!(decode(&bytes, &mut decoded[..32]).is_err());
        assert!(!encode(&[0, 255].repeat(9000), &mut bytes));
    }
}
