//! Форматирование, QR-код и подготовка изображений для Slint.

use chrono::{Local, TimeZone};
use image::codecs::jpeg::JpegEncoder;
use image::{DynamicImage, ExtendedColorType, ImageEncoder};
use slint::{Image, Rgba8Pixel, SharedPixelBuffer};

use trainchat_core::chat::MAX_CHAT_IMAGE_BYTES;
use trainchat_core::model::Movie;
use trainchat_core::proto::MediaInfo;

pub fn format_clock(millis: i64) -> String {
    Local
        .timestamp_millis_opt(millis)
        .single()
        .map(|value| value.format("%H:%M").to_string())
        .unwrap_or_else(|| "--:--".into())
}

pub fn format_relative(millis: i64) -> String {
    if millis <= 0 {
        return "ещё не подключались".into();
    }
    Local
        .timestamp_millis_opt(millis)
        .single()
        .map(|value| value.format("%d.%m %H:%M").to_string())
        .unwrap_or_else(|| "—".into())
}

pub fn format_duration(ms: i64) -> String {
    let total_seconds = (ms.max(0) as f64 / 1000.0).round() as i64;
    let hours = total_seconds / 3600;
    let minutes = (total_seconds % 3600) / 60;
    let seconds = total_seconds % 60;
    if hours > 0 {
        format!("{hours}:{minutes:02}:{seconds:02}")
    } else {
        format!("{minutes}:{seconds:02}")
    }
}

pub fn format_size(bytes: i64) -> String {
    if bytes <= 0 {
        return "размер неизвестен".into();
    }
    let value = bytes as f64;
    if value >= 1024.0 * 1024.0 * 1024.0 {
        format!("{:.2} ГБ", value / (1024.0 * 1024.0 * 1024.0))
    } else if value >= 1024.0 * 1024.0 {
        format!("{:.1} МБ", value / (1024.0 * 1024.0))
    } else {
        format!("{:.0} КБ", value / 1024.0)
    }
}

pub fn media_info_of_movie(movie: &Movie) -> MediaInfo {
    MediaInfo {
        name: Some(movie.name.clone()),
        size_bytes: movie.size_bytes,
        duration_ms: movie.duration_ms,
        sha256: movie.sha256.clone(),
    }
}

/// Ограничения на декодирование картинок: защита от «бомб» и OOM.
const MAX_DECODE_SIDE: u32 = 12_000;
const MAX_DECODE_PIXELS: u64 = 40_000_000;

/// Проверяет размеры изображения до полного декодирования и декодирует его.
fn decode_limited(raw: &[u8]) -> std::result::Result<DynamicImage, String> {
    let reader = image::ImageReader::new(std::io::Cursor::new(raw))
        .with_guessed_format()
        .map_err(|error| format!("не удалось открыть фото: {error}"))?;
    let (width, height) = reader
        .into_dimensions()
        .map_err(|error| format!("не удалось открыть фото: {error}"))?;
    if width == 0
        || height == 0
        || width > MAX_DECODE_SIDE
        || height > MAX_DECODE_SIDE
        || u64::from(width) * u64::from(height) > MAX_DECODE_PIXELS
    {
        return Err("фото слишком большое по размерам".into());
    }
    image::load_from_memory(raw).map_err(|error| format!("не удалось открыть фото: {error}"))
}

/// Сжимает выбранное фото до JPEG <= 180 КБ (как в старом приложении).
pub fn compress_image_for_chat(raw: &[u8]) -> std::result::Result<Vec<u8>, String> {
    let decoded = decode_limited(raw)?;
    for max_side in [1600u32, 1280, 1024, 800, 640] {
        let resized = if decoded.width() > max_side || decoded.height() > max_side {
            decoded.thumbnail(max_side, max_side)
        } else {
            decoded.clone()
        };
        let rgb = resized.to_rgb8();
        for quality in [82u8, 72, 62, 52, 42] {
            let mut out = Vec::new();
            let encoder = JpegEncoder::new_with_quality(&mut out, quality);
            if encoder
                .write_image(
                    rgb.as_raw(),
                    rgb.width(),
                    rgb.height(),
                    ExtendedColorType::Rgb8,
                )
                .is_err()
            {
                continue;
            }
            if out.len() <= MAX_CHAT_IMAGE_BYTES
                && trainchat_core::chat::validate_image(&out).is_ok()
            {
                return Ok(out);
            }
        }
    }
    Err("фото слишком большое даже после сжатия".into())
}

/// Рисует QR-код в PNG-подобный RGBA-буфер для Slint `Image`.
pub fn make_qr_image(text: &str) -> Option<Image> {
    let code = qrcode::QrCode::new(text.as_bytes()).ok()?;
    let modules = code.width();
    let quiet = 4usize;
    let scale = (256 / (modules + quiet * 2)).max(4);
    let side = (modules + quiet * 2) * scale;
    let colors = code.to_colors();
    let mut buffer = SharedPixelBuffer::<Rgba8Pixel>::new(side as u32, side as u32);
    let bytes = buffer.make_mut_bytes();
    bytes.fill(255);
    for y in 0..modules {
        for x in 0..modules {
            if colors[y * modules + x] != qrcode::types::Color::Dark {
                continue;
            }
            let start_x = (x + quiet) * scale;
            let start_y = (y + quiet) * scale;
            for dy in 0..scale {
                let row = (start_y + dy) * side;
                for dx in 0..scale {
                    let offset = (row + start_x + dx) * 4;
                    bytes[offset] = 0x0B;
                    bytes[offset + 1] = 0x12;
                    bytes[offset + 2] = 0x20;
                    bytes[offset + 3] = 0xFF;
                }
            }
        }
    }
    Some(Image::from_rgba8(buffer))
}

/// Декодирует картинку для показа в чате (уменьшая до разумного размера).
pub fn bytes_to_slint_image(bytes: &[u8]) -> Option<Image> {
    let decoded = decode_limited(bytes).ok()?;
    let limited: DynamicImage = if decoded.width() > 900 || decoded.height() > 900 {
        decoded.thumbnail(900, 900)
    } else {
        decoded
    };
    let rgba = limited.to_rgba8();
    let buffer = SharedPixelBuffer::<Rgba8Pixel>::clone_from_slice(
        rgba.as_raw(),
        rgba.width(),
        rgba.height(),
    );
    Some(Image::from_rgba8(buffer))
}

pub fn make_small_preview(bytes: &[u8]) -> Option<Image> {
    let decoded = decode_limited(bytes).ok()?;
    let rgba = decoded.thumbnail(160, 160).to_rgba8();
    let buffer = SharedPixelBuffer::<Rgba8Pixel>::clone_from_slice(
        rgba.as_raw(),
        rgba.width(),
        rgba.height(),
    );
    Some(Image::from_rgba8(buffer))
}
