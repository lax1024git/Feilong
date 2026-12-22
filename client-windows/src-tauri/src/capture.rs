use anyhow::{Context, Result};
use image::{codecs::jpeg::JpegEncoder, ExtendedColorType, ImageEncoder};
use scrap::{Capturer, Display};
use std::io::ErrorKind;
use std::sync::atomic::{AtomicU8, Ordering};
use std::thread;
use std::time::Duration;

/// DataChannel 默认 max-message-size 约 64KiB，超限会静默发不出去 → 对端黑屏。
pub const MAX_FRAME_BYTES: usize = 56 * 1024;

/// 0=smooth 1=balanced 2=sharp
pub static QUALITY: AtomicU8 = AtomicU8::new(1);

pub fn set_quality(a: &str) {
    let v = match a {
        "smooth" => 0,
        "sharp" => 2,
        _ => 1,
    };
    QUALITY.store(v, Ordering::Relaxed);
}

pub fn quality_params() -> (usize, u8, u64) {
    match QUALITY.load(Ordering::Relaxed) {
        0 => (960, 50, 90),
        2 => (1280, 68, 55),
        _ => (1100, 58, 70),
    }
}

pub struct DxgiCapture {
    capturer: Capturer,
    pub width: usize,
    pub height: usize,
}

impl DxgiCapture {
    pub fn primary() -> Result<Self> {
        let display = Display::primary().context("DXGI primary display")?;
        let width = display.width();
        let height = display.height();
        let capturer = Capturer::new(display).context("DXGI capturer")?;
        Ok(Self {
            capturer,
            width,
            height,
        })
    }

    pub fn grab_jpeg(&mut self, quality: u8, max_w: usize) -> Result<Vec<u8>> {
        self.grab_jpeg_budget(quality, max_w, MAX_FRAME_BYTES)
    }

    pub fn grab_jpeg_budget(&mut self, quality: u8, max_w: usize, max_bytes: usize) -> Result<Vec<u8>> {
        let frame = loop {
            match self.capturer.frame() {
                Ok(f) => break f,
                Err(ref e) if e.kind() == ErrorKind::WouldBlock => {
                    thread::sleep(Duration::from_millis(8));
                }
                Err(e) => return Err(e.into()),
            }
        };
        let w = self.width;
        let h = self.height;
        let stride = frame.len() / h;
        let mut rgb = vec![0u8; w * h * 3];
        for y in 0..h {
            for x in 0..w {
                let i = y * stride + x * 4;
                let o = (y * w + x) * 3;
                rgb[o] = frame[i + 2];
                rgb[o + 1] = frame[i + 1];
                rgb[o + 2] = frame[i];
            }
        }

        let mut cur_w = max_w.min(w).max(320);
        let mut q = quality.max(28);
        let mut last = Vec::new();
        for _ in 0..8 {
            let (ow, oh, pixels) = scale_rgb(&rgb, w, h, cur_w);
            let mut out = Vec::new();
            JpegEncoder::new_with_quality(&mut out, q).write_image(
                &pixels,
                ow as u32,
                oh as u32,
                ExtendedColorType::Rgb8,
            )?;
            last = out;
            if last.len() <= max_bytes {
                return Ok(last);
            }
            if last.len() > max_bytes * 2 {
                cur_w = (cur_w * 3 / 4).max(480);
            } else {
                q = q.saturating_sub(8).max(28);
                if q <= 28 {
                    cur_w = (cur_w * 4 / 5).max(480);
                }
            }
        }
        Ok(last)
    }
}

fn scale_rgb(rgb: &[u8], w: usize, h: usize, max_w: usize) -> (usize, usize, Vec<u8>) {
    if w <= max_w {
        return (w, h, rgb.to_vec());
    }
    let nh = (h * max_w / w).max(1);
    let img = image::RgbImage::from_raw(w as u32, h as u32, rgb.to_vec())
        .unwrap_or_else(|| image::RgbImage::new(w as u32, h as u32));
    let scaled = image::imageops::resize(
        &img,
        max_w as u32,
        nh as u32,
        image::imageops::FilterType::Triangle,
    );
    (max_w, nh, scaled.into_raw())
}

pub fn pack_frame(id: u32, jpeg: &[u8]) -> Vec<u8> {
    let mut buf = Vec::with_capacity(8 + jpeg.len());
    buf.extend_from_slice(b"FLJ1");
    buf.extend_from_slice(&id.to_be_bytes());
    buf.extend_from_slice(jpeg);
    buf
}

pub fn unpack_frame(data: &[u8]) -> Option<(u32, &[u8])> {
    if data.len() < 8 || &data[0..4] != b"FLJ1" {
        return None;
    }
    let id = u32::from_be_bytes(data[4..8].try_into().ok()?);
    Some((id, &data[8..]))
}
