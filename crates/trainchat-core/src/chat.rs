//! Доменный слой чата: состояние с индексом по id, сборка фото из частей,
//! валидация изображений и дедупликация.
//!
//! Главное отличие от старой реализации — операции не копируют весь список
//! сообщений и не ищут `firstOrNull` по всей истории: рядом с вектором
//! поддерживается `HashMap<id, index>`, а статусы обновляются батчем.

use std::collections::{HashMap, VecDeque};
use std::time::{Duration, Instant};

use crate::error::{Error, Result};
use crate::model::{ChatMessage, MessageStatus};

/// Максимальный размер фото в чате (как и раньше, 180 КБ).
pub const MAX_CHAT_IMAGE_BYTES: usize = 180_000;
/// Размер одного чанка фото. Оставляем запас под CBOR-заголовок и GCM-тег.
pub const IMAGE_CHUNK_BYTES: usize = 48_000;
/// Максимальное число частей одного фото.
pub const MAX_IMAGE_CHUNKS: usize = 16;
/// R11: срок незавершённой сборки фото по монотонным часам с последней
/// активности (заголовок/принятая часть). По истечении запись удаляется
/// синхронно, освобождая слот и удерживаемые байты.
pub const IMAGE_ASSEMBLY_TTL: Duration = Duration::from_secs(30);
const MAX_IMAGE_SIDE: u32 = 10_000;
const MAX_IMAGE_PIXELS: u64 = 40_000_000;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ImageKind {
    Jpeg,
    Png,
    WebP,
}

impl ImageKind {
    pub fn mime(self) -> &'static str {
        match self {
            ImageKind::Jpeg => "image/jpeg",
            ImageKind::Png => "image/png",
            ImageKind::WebP => "image/webp",
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ImageInfo {
    pub kind: ImageKind,
    pub width: u32,
    pub height: u32,
}

pub fn detect_image_kind(bytes: &[u8]) -> Option<ImageKind> {
    if bytes.len() >= 3 && bytes[0] == 0xFF && bytes[1] == 0xD8 && bytes[2] == 0xFF {
        return Some(ImageKind::Jpeg);
    }
    if bytes.len() >= 8 && bytes[..8] == [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A] {
        return Some(ImageKind::Png);
    }
    if bytes.len() >= 12 && &bytes[..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        return Some(ImageKind::WebP);
    }
    None
}

/// Проверяет формат, размер и измерения фото до сохранения.
pub fn validate_image(bytes: &[u8]) -> Result<ImageInfo> {
    if bytes.is_empty() {
        return Err(Error::invalid("empty image"));
    }
    if bytes.len() > MAX_CHAT_IMAGE_BYTES {
        return Err(Error::invalid(format!(
            "image is too large: {} > {MAX_CHAT_IMAGE_BYTES}",
            bytes.len()
        )));
    }
    let kind =
        detect_image_kind(bytes).ok_or_else(|| Error::invalid("unsupported image format"))?;
    let size = imagesize::blob_size(bytes)
        .map_err(|_| Error::invalid("image dimensions could not be parsed"))?;
    let (width, height) = (
        u32::try_from(size.width).unwrap_or(u32::MAX),
        u32::try_from(size.height).unwrap_or(u32::MAX),
    );
    if width == 0 || height == 0 || width > MAX_IMAGE_SIDE || height > MAX_IMAGE_SIDE {
        return Err(Error::invalid("image dimensions are out of range"));
    }
    if u64::from(width) * u64::from(height) > MAX_IMAGE_PIXELS {
        return Err(Error::invalid("image has too many pixels"));
    }
    Ok(ImageInfo {
        kind,
        width,
        height,
    })
}

/// Нарезает фото на бинарные чанки (без base64 и без перекодирования).
pub fn split_image_chunks(image: &[u8], chunk_size: usize) -> Result<Vec<Vec<u8>>> {
    if chunk_size == 0 {
        return Err(Error::invalid("chunk size must be positive"));
    }
    if image.is_empty() {
        return Ok(Vec::new());
    }
    let chunks: Vec<Vec<u8>> = image.chunks(chunk_size).map(|part| part.to_vec()).collect();
    if chunks.len() > MAX_IMAGE_CHUNKS {
        return Err(Error::invalid("too many image chunks"));
    }
    Ok(chunks)
}

/// true — фото не влезает в одно сообщение и должно уйти чанками.
pub fn needs_chunks(image: &[u8]) -> bool {
    image.len() > IMAGE_CHUNK_BYTES
}

struct PendingImage {
    total: usize,
    parts: Vec<Option<Vec<u8>>>,
    received_bytes: usize,
    updated_at: Instant,
}

/// Собирает фото из чанков. Ограничивает число частей и общий размер,
/// отклоняет дубли и несогласованные `total`. R11: незавершённые сборки
/// истекают по монотонным часам (`IMAGE_ASSEMBLY_TTL`) и удаляются
/// синхронно при приёме/по явному вызову.
#[derive(Default)]
pub struct ImageAssembler {
    pending: HashMap<String, PendingImage>,
}

impl ImageAssembler {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn receive_chunk(
        &mut self,
        message_id: &str,
        index: u32,
        total: u32,
        data: &[u8],
    ) -> Result<Option<Vec<u8>>> {
        self.receive_chunk_at(message_id, index, total, data, Instant::now())
    }

    /// R11: приём части с явным монотонным временем (тестовые часы).
    /// Просроченные записи удаляются синхронно до проверки лимита слотов;
    /// каждая принятая часть продлевает срок сборки.
    pub fn receive_chunk_at(
        &mut self,
        message_id: &str,
        index: u32,
        total: u32,
        data: &[u8],
        now: Instant,
    ) -> Result<Option<Vec<u8>>> {
        self.expire_at(now, IMAGE_ASSEMBLY_TTL);
        let total = total as usize;
        let index = index as usize;
        if total == 0 || total > MAX_IMAGE_CHUNKS || index >= total {
            return Err(Error::invalid("invalid image chunk index/total"));
        }
        if data.is_empty() || data.len() > IMAGE_CHUNK_BYTES + 1024 {
            return Err(Error::invalid("invalid image chunk size"));
        }

        const MAX_PENDING_IMAGES: usize = 16;
        if !self.pending.contains_key(message_id) && self.pending.len() >= MAX_PENDING_IMAGES {
            return Err(Error::invalid("too many pending images"));
        }
        let pending = self
            .pending
            .entry(message_id.to_string())
            .or_insert_with(|| PendingImage {
                total,
                parts: vec![None; total],
                received_bytes: 0,
                updated_at: now,
            });
        if pending.total != total {
            self.pending.remove(message_id);
            return Err(Error::invalid("inconsistent image chunk total"));
        }
        if pending.parts[index].is_some() {
            self.pending.remove(message_id);
            return Err(Error::invalid("duplicate image chunk"));
        }
        if pending.received_bytes + data.len() > MAX_CHAT_IMAGE_BYTES {
            self.pending.remove(message_id);
            return Err(Error::invalid("assembled image is too large"));
        }
        pending.parts[index] = Some(data.to_vec());
        pending.received_bytes += data.len();
        pending.updated_at = now;

        let complete = pending.parts.iter().all(Option::is_some);
        if !complete {
            return Ok(None);
        }
        let pending = self.pending.remove(message_id).expect("pending exists");
        let mut image = Vec::with_capacity(pending.received_bytes);
        for part in pending.parts {
            image.extend_from_slice(&part.expect("complete"));
        }
        validate_image(&image)?;
        Ok(Some(image))
    }

    /// R11: синхронно удаляет незавершённые сборки, простые дольше `ttl` по
    /// монотонным часам. Возвращает число удалённых записей.
    pub fn expire_at(&mut self, now: Instant, ttl: Duration) -> usize {
        let before = self.pending.len();
        self.pending
            .retain(|_, pending| now.saturating_duration_since(pending.updated_at) < ttl);
        before - self.pending.len()
    }

    /// R11: байты, удерживаемые незавершёнными сборками (принятые части).
    pub fn pending_bytes(&self) -> usize {
        self.pending
            .values()
            .map(|pending| pending.received_bytes)
            .sum()
    }

    pub fn is_pending(&self, message_id: &str) -> bool {
        self.pending.contains_key(message_id)
    }

    pub fn pending_count(&self) -> usize {
        self.pending.len()
    }

    /// Отменяет сборку одного фото (например, при ошибке подписи чанка).
    pub fn cancel(&mut self, message_id: &str) {
        self.pending.remove(message_id);
    }

    pub fn clear(&mut self) {
        self.pending.clear();
    }
}

/// Ограниченное множество недавно виденных id (защита от повторов).
pub struct BoundedDedupSet {
    order: VecDeque<String>,
    seen: HashMap<String, ()>,
    capacity: usize,
}

impl BoundedDedupSet {
    pub fn new(capacity: usize) -> Self {
        Self {
            order: VecDeque::new(),
            seen: HashMap::new(),
            capacity: capacity.max(1),
        }
    }

    /// true — id новый; false — уже встречался.
    pub fn insert(&mut self, id: &str) -> bool {
        if self.seen.contains_key(id) {
            return false;
        }
        self.seen.insert(id.to_string(), ());
        self.order.push_back(id.to_string());
        while self.order.len() > self.capacity {
            if let Some(oldest) = self.order.pop_front() {
                self.seen.remove(&oldest);
            }
        }
        true
    }

    pub fn contains(&self, id: &str) -> bool {
        self.seen.contains_key(id)
    }

    pub fn len(&self) -> usize {
        self.seen.len()
    }

    pub fn is_empty(&self) -> bool {
        self.seen.is_empty()
    }
}

/// Состояние чата с O(1) доступом по id и точечными обновлениями.
/// Вектор сохраняет порядок сообщений (как `LazyColumn`), а операции
/// не копируют его целиком на каждое изменение.
#[derive(Default)]
pub struct ChatState {
    messages: Vec<ChatMessage>,
    index: HashMap<String, usize>,
    revision: u64,
}

impl ChatState {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn from_messages(messages: Vec<ChatMessage>) -> Self {
        let mut state = Self::new();
        for message in messages {
            state.append_or_replace(message);
        }
        state
    }

    pub fn revision(&self) -> u64 {
        self.revision
    }

    fn bump(&mut self) {
        self.revision = self.revision.wrapping_add(1);
    }

    pub fn len(&self) -> usize {
        self.messages.len()
    }

    pub fn is_empty(&self) -> bool {
        self.messages.is_empty()
    }

    pub fn messages(&self) -> &[ChatMessage] {
        &self.messages
    }

    pub fn message(&self, id: &str) -> Option<&ChatMessage> {
        self.index
            .get(id)
            .and_then(|&index| self.messages.get(index))
    }

    pub fn index_of(&self, id: &str) -> Option<usize> {
        self.index.get(id).copied()
    }

    /// Добавляет сообщение или заменяет существующее с тем же id (O(1) по индексу).
    pub fn append_or_replace(&mut self, message: ChatMessage) {
        match self.index.get(&message.id) {
            Some(&position) => {
                self.messages[position] = message;
            }
            None => {
                self.index.insert(message.id.clone(), self.messages.len());
                self.messages.push(message);
            }
        }
        self.bump();
    }

    pub fn update_status(&mut self, id: &str, status: MessageStatus) -> bool {
        let Some(&position) = self.index.get(id) else {
            return false;
        };
        let message = &mut self.messages[position];
        if message.status == status {
            return false;
        }
        message.status = status;
        self.bump();
        true
    }

    /// Батчевое обновление статусов: одна ревизия на всю пачку.
    pub fn update_statuses(&mut self, ids: &[String], status: MessageStatus) -> usize {
        let mut changed = 0;
        for id in ids {
            if let Some(&position) = self.index.get(id) {
                let message = &mut self.messages[position];
                if message.status != status {
                    message.status = status;
                    changed += 1;
                }
            }
        }
        if changed > 0 {
            self.bump();
        }
        changed
    }

    /// Список сообщений собеседников, которые ещё не прочитаны мной.
    pub fn unread_ids_from_others(&self) -> Vec<String> {
        self.messages
            .iter()
            .filter(|message| {
                !message.is_mine
                    && !message.is_system
                    && !message.deleted
                    && message.status != MessageStatus::Read
            })
            .map(|message| message.id.clone())
            .collect()
    }

    /// Применяет батчевый ack собеседника к моим сообщениям.
    pub fn apply_ack(&mut self, ids: &[String], read: bool) -> usize {
        let target = if read {
            MessageStatus::Read
        } else {
            MessageStatus::Delivered
        };
        let mut changed = 0;
        for id in ids {
            if let Some(&position) = self.index.get(id) {
                let message = &mut self.messages[position];
                if message.is_mine
                    && message.status != target
                    && (read || message.status != MessageStatus::Read)
                {
                    message.status = target;
                    changed += 1;
                }
            }
        }
        if changed > 0 {
            self.bump();
        }
        changed
    }

    pub fn edit(&mut self, id: &str, text: &str, edited_at_millis: i64) -> bool {
        let Some(&position) = self.index.get(id) else {
            return false;
        };
        let message = &mut self.messages[position];
        if message.deleted {
            return false;
        }
        message.text = text.to_string();
        message.edited_at_millis = Some(edited_at_millis);
        self.bump();
        true
    }

    pub fn delete(&mut self, id: &str) -> bool {
        let Some(&position) = self.index.get(id) else {
            return false;
        };
        let message = &mut self.messages[position];
        message.deleted = true;
        message.text.clear();
        message.image = None;
        message.reactions.clear();
        self.bump();
        true
    }

    pub fn add_reaction(&mut self, id: &str, emoji: &str) -> bool {
        let Some(&position) = self.index.get(id) else {
            return false;
        };
        *self.messages[position]
            .reactions
            .entry(emoji.to_string())
            .or_insert(0) += 1;
        self.bump();
        true
    }

    /// Декремент счётчика реакции. При обнулении запись удаляется, чтобы в
    /// состоянии и в хранилище не оставалось «нулевых» реакций. Счётчик
    /// никогда не уходит в минус: снятие несуществующей реакции — no-op.
    pub fn remove_reaction(&mut self, id: &str, emoji: &str) -> bool {
        let Some(&position) = self.index.get(id) else {
            return false;
        };
        let message = &mut self.messages[position];
        let Some(&count) = message.reactions.get(emoji) else {
            return false;
        };
        if count == 0 {
            return false;
        }
        if count == 1 {
            message.reactions.remove(emoji);
        } else {
            message.reactions.insert(emoji.to_string(), count - 1);
        }
        self.bump();
        true
    }

    pub fn set_image(&mut self, id: &str, image: Vec<u8>) -> bool {
        let Some(&position) = self.index.get(id) else {
            return false;
        };
        self.messages[position].image = Some(image);
        self.bump();
        true
    }

    pub fn clear(&mut self) {
        self.messages.clear();
        self.index.clear();
        self.bump();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn png_bytes(width: u32, height: u32) -> Vec<u8> {
        // Минимальный PNG-заголовок: сигнатура + IHDR с размерами.
        let mut bytes = vec![0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A];
        bytes.extend_from_slice(&13u32.to_be_bytes());
        bytes.extend_from_slice(b"IHDR");
        bytes.extend_from_slice(&width.to_be_bytes());
        bytes.extend_from_slice(&height.to_be_bytes());
        bytes.extend_from_slice(&[8, 6, 0, 0, 0]);
        bytes.extend_from_slice(&[0, 0, 0, 0]);
        bytes
    }

    #[test]
    fn validate_image_accepts_small_png_and_rejects_bad() {
        let info = validate_image(&png_bytes(320, 240)).unwrap();
        assert_eq!(info.kind, ImageKind::Png);
        assert_eq!((info.width, info.height), (320, 240));
        assert_eq!(info.kind.mime(), "image/png");

        assert!(validate_image(&[]).is_err());
        assert!(validate_image(b"not an image").is_err());
        assert!(validate_image(&png_bytes(20_000, 20_000)).is_err());
        assert!(validate_image(&vec![0u8; MAX_CHAT_IMAGE_BYTES + 1]).is_err());
    }

    #[test]
    fn assembler_rebuilds_image_and_limits_state() {
        let image = png_bytes(100, 100);
        let chunks = split_image_chunks(&image, 16).unwrap();
        assert!(chunks.len() > 1);

        let mut assembler = ImageAssembler::new();
        for (index, chunk) in chunks.iter().enumerate().take(chunks.len() - 1) {
            assert!(
                assembler
                    .receive_chunk("m1", index as u32, chunks.len() as u32, chunk)
                    .unwrap()
                    .is_none()
            );
        }
        let assembled = assembler
            .receive_chunk(
                "m1",
                (chunks.len() - 1) as u32,
                chunks.len() as u32,
                chunks.last().unwrap(),
            )
            .unwrap();
        assert_eq!(assembled, Some(image));
        assert_eq!(assembler.pending_count(), 0);

        // Дубликат индекса отклоняется.
        assert!(assembler.receive_chunk("m2", 0, 2, &[1, 2, 3]).is_ok());
        assert!(assembler.receive_chunk("m2", 0, 2, &[1, 2, 3]).is_err());
        assert_eq!(assembler.pending_count(), 0);

        // Несогласованный total сбрасывает запись.
        assert!(assembler.receive_chunk("m3", 0, 2, &[1, 2]).is_ok());
        assert!(assembler.receive_chunk("m3", 1, 3, &[3]).is_err());
        assert!(!assembler.is_pending("m3"));
    }

    #[test]
    fn assembler_cancel_and_pending_cap() {
        let mut assembler = ImageAssembler::new();
        assembler.receive_chunk("m1", 0, 2, &[1, 2, 3]).unwrap();
        assert!(assembler.is_pending("m1"));
        assembler.cancel("m1");
        assert!(!assembler.is_pending("m1"));
        assert_eq!(assembler.pending_count(), 0);

        for index in 0..16 {
            let id = format!("p{index}");
            assembler.receive_chunk(&id, 0, 2, &[1, 2, 3]).unwrap();
        }
        assert_eq!(assembler.pending_count(), 16);
        assert!(assembler.receive_chunk("overflow", 0, 2, &[1]).is_err());
        assert_eq!(assembler.pending_count(), 16);
    }

    /// Детерминированный xorshift64* PRNG для fuzz-векторов (TEST-07):
    /// фиксированный seed, без зависимости от rand.
    struct FuzzRng(u64);

    impl FuzzRng {
        fn new(seed: u64) -> Self {
            Self(seed | 1)
        }

        fn next_u64(&mut self) -> u64 {
            let mut x = self.0;
            x ^= x >> 12;
            x ^= x << 25;
            x ^= x >> 27;
            self.0 = x;
            x.wrapping_mul(0x2545_F491_4F6C_DD1D)
        }

        fn below(&mut self, n: usize) -> usize {
            (self.next_u64() % n as u64) as usize
        }

        fn byte(&mut self) -> u8 {
            (self.next_u64() >> 56) as u8
        }
    }

    #[test]
    fn fuzz_image_chunk_parameters_never_panic_and_stay_bounded() {
        let totals = [0u32, 1, 2, 3, 16, 17, 100, u32::MAX];
        let sizes = [
            0usize,
            1,
            100,
            IMAGE_CHUNK_BYTES,
            IMAGE_CHUNK_BYTES + 1024,
            IMAGE_CHUNK_BYTES + 1025,
            MAX_CHAT_IMAGE_BYTES + 1,
            1_000_000,
        ];
        let mut rng = FuzzRng::new(0x1A6E_0001);
        let mut rejected = 0usize;
        for _ in 0..2000 {
            let total = totals[rng.below(totals.len())];
            let index = (rng.next_u64() as u32) % 20;
            let size = sizes[rng.below(sizes.len())];
            let data = vec![rng.byte(); size];
            let mut assembler = ImageAssembler::new();
            let result = assembler.receive_chunk("m", index, total, &data);
            let invalid = total == 0
                || total as usize > MAX_IMAGE_CHUNKS
                || index >= total
                || data.is_empty()
                || data.len() > IMAGE_CHUNK_BYTES + 1024;
            if invalid {
                assert!(result.is_err(), "index={index} total={total} size={size}");
                rejected += 1;
            }
            if let Ok(Some(image)) = &result {
                assert!(image.len() <= MAX_CHAT_IMAGE_BYTES);
                assert!(validate_image(image).is_ok());
            }
            assert!(assembler.pending_count() <= 16);
        }
        assert!(
            rejected > 1000,
            "большинство случайных параметров невалидны"
        );

        // Граница размера чанка: +1024 байт запаса проходит, +1025 — нет.
        let mut assembler = ImageAssembler::new();
        let at_limit = vec![7u8; IMAGE_CHUNK_BYTES + 1024];
        assert!(assembler.receive_chunk("b1", 0, 2, &at_limit).is_ok());
        assert!(
            assembler
                .receive_chunk("b2", 0, 2, &vec![7u8; IMAGE_CHUNK_BYTES + 1025])
                .is_err()
        );
    }

    #[test]
    fn fuzz_mutated_image_chunk_sequences_never_panic() {
        let image = png_bytes(64, 48);
        let chunks = split_image_chunks(&image, 16).unwrap();
        let mut rng = FuzzRng::new(0x1A6E_5EED);
        for round in 0..200 {
            let message_id = format!("fuzz-api{round}");
            let mut assembler = ImageAssembler::new();
            // Случайная последовательность: порядок, дубли, битые total/index,
            // подмешанные oversize-чанки. Главное — нет паник и лимиты целы.
            for _ in 0..40 {
                let at = rng.below(chunks.len());
                let index = [at as u32, u32::MAX, 0, 17][rng.below(4)];
                let total = [chunks.len() as u32, 0, 1, 16, 17, u32::MAX][rng.below(6)];
                let mut data = chunks[at].clone();
                if rng.below(4) == 0 {
                    data = vec![rng.byte(); (rng.next_u64() as usize) % 300_000];
                }
                if let Ok(Some(assembled)) =
                    assembler.receive_chunk(&message_id, index, total, &data)
                {
                    assert!(assembled.len() <= MAX_CHAT_IMAGE_BYTES);
                    // Завершённая сборка обязана быть валидным изображением.
                    assert!(validate_image(&assembled).is_ok());
                }
                assert!(assembler.pending_count() <= 16);
            }
        }

        // Накопление сверх MAX_CHAT_IMAGE_BYTES отклоняется и сбрасывает запись.
        let mut assembler = ImageAssembler::new();
        let full = vec![9u8; IMAGE_CHUNK_BYTES];
        let mut rejected = false;
        for index in 0..MAX_IMAGE_CHUNKS as u32 {
            if assembler
                .receive_chunk("big", index, MAX_IMAGE_CHUNKS as u32, &full)
                .is_err()
            {
                rejected = true;
                break;
            }
        }
        assert!(rejected, "16×48 КБ не должны влезать в лимит изображения");
        assert!(!assembler.is_pending("big"));

        // Фазз самого validate_image: случайные заголовки PNG.
        let mut rng = FuzzRng::new(0x0916_5EED);
        for _ in 0..2000 {
            let mut bytes = (0..rng.below(120)).map(|_| rng.byte()).collect::<Vec<u8>>();
            if rng.below(2) == 0 && bytes.len() >= 24 {
                bytes[..8].copy_from_slice(&[0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]);
                let width = rng.next_u64() as u32;
                let height = rng.next_u64() as u32;
                bytes[16..20].copy_from_slice(&width.to_be_bytes());
                bytes[20..24].copy_from_slice(&height.to_be_bytes());
            }
            if let Ok(info) = validate_image(&bytes) {
                assert!(info.width <= MAX_IMAGE_SIDE && info.height <= MAX_IMAGE_SIDE);
                assert!(bytes.len() <= MAX_CHAT_IMAGE_BYTES);
            }
        }
    }

    #[test]
    fn assembler_rejects_corrupt_assembled_image() {
        let mut assembler = ImageAssembler::new();
        assembler.receive_chunk("m1", 0, 2, &[1, 2, 3]).unwrap();
        assert!(assembler.receive_chunk("m1", 1, 2, &[4, 5, 6]).is_err());
        assert_eq!(assembler.pending_count(), 0);
    }

    #[test]
    fn chunk_count_is_bounded() {
        let too_big = vec![0u8; IMAGE_CHUNK_BYTES * (MAX_IMAGE_CHUNKS + 1)];
        assert!(split_image_chunks(&too_big, IMAGE_CHUNK_BYTES).is_err());
        let fits = vec![0u8; IMAGE_CHUNK_BYTES * MAX_IMAGE_CHUNKS];
        assert_eq!(
            split_image_chunks(&fits, IMAGE_CHUNK_BYTES).unwrap().len(),
            MAX_IMAGE_CHUNKS
        );
    }

    #[test]
    fn dedup_set_evicts_oldest() {
        let mut set = BoundedDedupSet::new(3);
        assert!(set.insert("a"));
        assert!(!set.insert("a"));
        assert!(set.insert("b"));
        assert!(set.insert("c"));
        assert!(set.insert("d"));
        assert!(!set.contains("a"));
        assert!(set.contains("d"));
        assert_eq!(set.len(), 3);
    }

    #[test]
    fn state_index_is_consistent_after_updates() {
        let mut state = ChatState::new();
        for index in 0..100 {
            state.append_or_replace(ChatMessage::new_text(
                format!("m{index}"),
                "r",
                format!("text {index}"),
                index,
                index % 2 == 0,
            ));
        }
        assert_eq!(state.len(), 100);
        assert_eq!(state.message("m42").unwrap().text, "text 42");
        assert_eq!(state.index_of("m99"), Some(99));

        // Замена по id не меняет длину и позицию.
        let mut replacement = state.message("m42").unwrap().clone();
        replacement.text = "edited".into();
        state.append_or_replace(replacement);
        assert_eq!(state.len(), 100);
        assert_eq!(state.index_of("m42"), Some(42));
        assert_eq!(state.message("m42").unwrap().text, "edited");

        assert!(state.update_status("m0", MessageStatus::Delivered));
        assert!(!state.update_status("m0", MessageStatus::Delivered));
        assert!(!state.update_status("missing", MessageStatus::Read));
    }

    #[test]
    fn batch_read_ack_and_unread_ids() {
        let mut state = ChatState::new();
        for index in 0..50 {
            state.append_or_replace(ChatMessage::new_text(
                format!("m{index}"),
                "r",
                "x",
                index,
                index % 2 == 0,
            ));
        }
        let unread = state.unread_ids_from_others();
        assert_eq!(unread.len(), 25);
        assert_eq!(state.update_statuses(&unread, MessageStatus::Read), 25);
        assert!(state.unread_ids_from_others().is_empty());

        let mine: Vec<String> = (0..50)
            .filter(|i| i % 2 == 0)
            .map(|i| format!("m{i}"))
            .collect();
        let revision = state.revision();
        assert_eq!(state.apply_ack(&mine, true), 25);
        assert!(state.revision() > revision);
        for id in &mine {
            assert_eq!(state.message(id).unwrap().status, MessageStatus::Read);
        }
        // Delivered не откатывает Read.
        assert_eq!(state.apply_ack(&mine, false), 0);
    }

    #[test]
    fn edit_delete_reaction_image() {
        let mut state =
            ChatState::from_messages(vec![ChatMessage::new_text("m1", "r", "old", 1, true)]);
        assert!(state.edit("m1", "new", 5));
        assert_eq!(state.message("m1").unwrap().edited_at_millis, Some(5));
        assert!(state.add_reaction("m1", "👍"));
        assert!(state.add_reaction("m1", "👍"));
        assert_eq!(state.message("m1").unwrap().reactions.get("👍"), Some(&2));
        assert!(state.set_image("m1", png_bytes(10, 10)));
        assert!(state.message("m1").unwrap().image.is_some());

        assert!(state.delete("m1"));
        let message = state.message("m1").unwrap();
        assert!(message.deleted);
        assert!(message.text.is_empty());
        assert!(message.image.is_none());
        assert!(message.reactions.is_empty());
        assert!(!state.edit("m1", "again", 10));
        assert!(!state.delete("missing"));
    }

    #[test]
    fn remove_reaction_decrements_without_negative_counts() {
        let mut state =
            ChatState::from_messages(vec![ChatMessage::new_text("m1", "r", "x", 1, true)]);
        // Снятия нет ни в одной записи — no-op, ревизия не меняется.
        let revision = state.revision();
        assert!(!state.remove_reaction("m1", "👍"));
        assert!(!state.remove_reaction("missing", "👍"));
        assert_eq!(state.revision(), revision);

        assert!(state.add_reaction("m1", "👍"));
        assert!(state.add_reaction("m1", "👍"));
        assert_eq!(state.message("m1").unwrap().reactions.get("👍"), Some(&2));
        assert!(state.remove_reaction("m1", "👍"));
        assert_eq!(state.message("m1").unwrap().reactions.get("👍"), Some(&1));
        assert!(state.revision() > revision);

        // Обнуление удаляет запись; повторное снятие не уходит в минус.
        assert!(state.remove_reaction("m1", "👍"));
        assert!(!state.message("m1").unwrap().reactions.contains_key("👍"));
        let after = state.revision();
        assert!(!state.remove_reaction("m1", "👍"));
        assert_eq!(state.revision(), after);
        assert!(state.message("m1").unwrap().reactions.is_empty());
    }

    /// Статусы, однажды пришедшие ack'ом и сохранённые в SQLite, остаются
    /// Read и после повторной загрузки/повторного ack из прошлой сессии.
    #[test]
    fn ack_from_previous_session_is_not_lost() {
        let mut loaded = ChatMessage::new_text("m1", "r", "x", 1, true);
        loaded.status = MessageStatus::Read;
        let mut delivered = ChatMessage::new_text("m2", "r", "y", 2, true);
        delivered.status = MessageStatus::Delivered;
        let mut state = ChatState::from_messages(vec![loaded, delivered]);
        assert_eq!(state.message("m1").unwrap().status, MessageStatus::Read);
        assert_eq!(
            state.message("m2").unwrap().status,
            MessageStatus::Delivered
        );

        // Батчевый ack (read=false) из старой сессии не откатывает Read
        // и не меняет уже сохранённый Delivered.
        let ids = vec!["m1".to_string(), "m2".to_string()];
        let revision = state.revision();
        assert_eq!(state.apply_ack(&ids, false), 0);
        assert_eq!(state.revision(), revision);
        assert_eq!(state.message("m1").unwrap().status, MessageStatus::Read);
        assert_eq!(
            state.message("m2").unwrap().status,
            MessageStatus::Delivered
        );

        // Повторный read-ack идемпотентен: статус уже Read, ревизия не растёт.
        assert_eq!(state.apply_ack(&ids, true), 1);
        assert_eq!(state.message("m1").unwrap().status, MessageStatus::Read);
        assert_eq!(state.message("m2").unwrap().status, MessageStatus::Read);
        let after = state.revision();
        assert_eq!(state.apply_ack(&ids, true), 0);
        assert_eq!(state.revision(), after);
    }

    #[test]
    fn assembler_expires_stale_parts_by_monotonic_clock_and_frees_slots() {
        let base = Instant::now();
        let mut assembler = ImageAssembler::new();
        for index in 0..16 {
            let id = format!("p{index}");
            assembler
                .receive_chunk_at(&id, 0, 2, &[1, 2, 3], base)
                .unwrap();
        }
        assert_eq!(assembler.pending_count(), 16);
        assert_eq!(assembler.pending_bytes(), 48);
        assert!(
            assembler
                .receive_chunk_at("overflow", 0, 2, &[1], base)
                .is_err()
        );

        // До истечения TTL записи сохраняются.
        assert_eq!(
            assembler.expire_at(
                base + IMAGE_ASSEMBLY_TTL - Duration::from_millis(1),
                IMAGE_ASSEMBLY_TTL
            ),
            0
        );
        // Ровно на границе TTL все сборки удаляются синхронно, байты и слоты
        // освобождаются; новое фото принимается без перезапуска.
        assert_eq!(
            assembler.expire_at(base + IMAGE_ASSEMBLY_TTL, IMAGE_ASSEMBLY_TTL),
            16
        );
        assert_eq!(assembler.pending_count(), 0);
        assert_eq!(assembler.pending_bytes(), 0);
        assert!(
            assembler
                .receive_chunk_at("p0", 0, 2, &[9], base + IMAGE_ASSEMBLY_TTL)
                .unwrap()
                .is_none()
        );
        assert!(assembler.is_pending("p0"));
        assert_eq!(assembler.pending_bytes(), 1);

        // Активная сборка продлевает срок: старая запись истекает, обновлённая
        // остаётся, удерживаемые байты считаются только по оставшейся.
        let mut assembler = ImageAssembler::new();
        assembler
            .receive_chunk_at("keep", 0, 3, &[1, 2], base)
            .unwrap();
        assembler
            .receive_chunk_at("drop", 0, 2, &[3, 4, 5], base)
            .unwrap();
        let halfway = base + IMAGE_ASSEMBLY_TTL / 2;
        assert!(
            assembler
                .receive_chunk_at("keep", 1, 3, &[6, 7, 8, 9], halfway)
                .unwrap()
                .is_none()
        );
        assert_eq!(assembler.pending_bytes(), 9);
        let after_drop = base + IMAGE_ASSEMBLY_TTL + Duration::from_millis(1);
        assert_eq!(assembler.expire_at(after_drop, IMAGE_ASSEMBLY_TTL), 1);
        assert!(assembler.is_pending("keep"));
        assert!(!assembler.is_pending("drop"));
        assert_eq!(assembler.pending_bytes(), 6);
    }

    #[test]
    fn assembler_tracks_bytes_until_success_cancel_and_late_chunk() {
        let base = Instant::now();
        let image = png_bytes(64, 48);
        let chunks = split_image_chunks(&image, 16).unwrap();
        assert!(chunks.len() > 1);
        let total = chunks.len() as u32;
        let mut assembler = ImageAssembler::new();
        assert!(
            assembler
                .receive_chunk_at("m1", 0, total, &chunks[0], base)
                .unwrap()
                .is_none()
        );
        assert_eq!(assembler.pending_bytes(), chunks[0].len());
        let mut last = None;
        for (index, chunk) in chunks.iter().enumerate().skip(1) {
            let now = base + Duration::from_millis(index as u64);
            last = assembler
                .receive_chunk_at("m1", index as u32, total, chunk, now)
                .unwrap();
        }
        assert_eq!(last, Some(image));
        assert_eq!(assembler.pending_count(), 0);
        assert_eq!(assembler.pending_bytes(), 0);

        // Отмена/ошибка освобождают байты немедленно.
        assembler
            .receive_chunk_at("m2", 0, 2, &[1, 2, 3], base)
            .unwrap();
        assert_eq!(assembler.pending_bytes(), 3);
        assembler.cancel("m2");
        assert_eq!(assembler.pending_bytes(), 0);

        // Поздняя часть после истечения срока не оставляет удерживаемых байт.
        assembler
            .receive_chunk_at("late", 0, 2, &[5, 6], base)
            .unwrap();
        let expired_at = base + IMAGE_ASSEMBLY_TTL + Duration::from_millis(5);
        assert_eq!(assembler.expire_at(expired_at, IMAGE_ASSEMBLY_TTL), 1);
        assert_eq!(assembler.pending_bytes(), 0);
        assert!(
            assembler
                .receive_chunk_at("late", 1, 2, &[7, 8], expired_at)
                .is_ok()
        );
        assert_eq!(assembler.pending_bytes(), 2);
    }
}
