//! Синхронизация воспроизведения: оценка смещения часов (Кристиан),
//! политика коррекции расхождения и расчёт целевой позиции по якорю хоста.
//!
//! Логика отделена от сети и плеера и покрыта тестами; UI/плеер только
//! передают `now_nanos` и позицию.

use std::collections::{HashMap, VecDeque};

use crate::proto::PlaybackAction;

/// Верхняя граница позиции воспроизведения (7 суток).
pub const MAX_POSITION_MS: i64 = 604_800_000;

pub const PING_INTERVAL_MS: u64 = 2_000;
pub const POWER_SAVE_PING_MS: u64 = 30_000;
pub const POWER_SAVE_DEAD_ZONE_MS: i64 = 120;
pub const PENDING_PING_TTL_NANOS: i64 = 60_000_000_000;

/// Медиана последних замеров смещения часов.
#[derive(Clone, Debug)]
pub struct ClockOffsetEstimator {
    window_size: usize,
    samples: VecDeque<i64>,
}

impl Default for ClockOffsetEstimator {
    fn default() -> Self {
        Self::new(8)
    }
}

impl ClockOffsetEstimator {
    pub fn new(window_size: usize) -> Self {
        Self {
            window_size: window_size.max(1),
            samples: VecDeque::new(),
        }
    }

    pub fn add(&mut self, offset_nanos: i64) {
        self.samples.push_back(offset_nanos);
        while self.samples.len() > self.window_size {
            self.samples.pop_front();
        }
    }

    pub fn offset_nanos(&self) -> Option<i64> {
        if self.samples.is_empty() {
            return None;
        }
        let mut sorted: Vec<i64> = self.samples.iter().copied().collect();
        sorted.sort_unstable();
        Some(sorted[sorted.len() / 2])
    }

    pub fn sample_count(&self) -> usize {
        self.samples.len()
    }

    pub fn reset(&mut self) {
        self.samples.clear();
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum DriftDecision {
    Keep,
    AdjustSpeed(f64),
    Seek,
}

/// Маленькое расхождение игнорируем, среднее лечим скоростью, большое — перемоткой.
#[derive(Clone, Copy, Debug)]
pub struct DriftController {
    pub dead_zone_ms: i64,
    pub seek_threshold_ms: i64,
    pub max_speed_delta: f64,
}

impl Default for DriftController {
    fn default() -> Self {
        Self {
            dead_zone_ms: 40,
            seek_threshold_ms: 120,
            max_speed_delta: 0.05,
        }
    }
}

impl DriftController {
    pub fn decide(&self, error_ms: i64) -> DriftDecision {
        let abs = error_ms.abs();
        if abs < self.dead_zone_ms {
            DriftDecision::Keep
        } else if abs > self.seek_threshold_ms {
            DriftDecision::Seek
        } else {
            let delta =
                (error_ms as f64 / 4000.0).clamp(-self.max_speed_delta, self.max_speed_delta);
            DriftDecision::AdjustSpeed(1.0 + delta)
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct Correction {
    pub seek_to_ms: Option<i64>,
    pub speed: Option<f64>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Anchor {
    pub position_ms: i64,
    pub host_time_nanos: i64,
    pub playing: bool,
}

/// Чистое состояние синхронизации без сети и таймеров.
pub struct SyncCore {
    is_host: bool,
    offsets: ClockOffsetEstimator,
    drift: DriftController,
    anchor: Option<Anchor>,
    anchor_received_at_nanos: Option<i64>,
    local_change_at_nanos: Option<i64>,
    pending_pings: HashMap<u64, i64>,
    next_nonce: u64,
    pong_count: u64,
    pub background_paused: bool,
    pub power_saving: bool,
    pub audio_offset_ms: i64,
}

impl SyncCore {
    pub fn new(is_host: bool) -> Self {
        Self {
            is_host,
            offsets: ClockOffsetEstimator::default(),
            drift: DriftController::default(),
            anchor: None,
            anchor_received_at_nanos: None,
            local_change_at_nanos: None,
            pending_pings: HashMap::new(),
            next_nonce: 0,
            pong_count: 0,
            background_paused: false,
            power_saving: false,
            audio_offset_ms: 0,
        }
    }

    pub fn set_drift(&mut self, drift: DriftController) {
        self.drift = drift;
    }

    /// Гость: создать Ping и запомнить время отправки.
    pub fn next_ping(&mut self, now_nanos: i64) -> (u64, i64) {
        let nonce = self.next_nonce;
        self.next_nonce = self.next_nonce.wrapping_add(1);
        self.pending_pings.insert(nonce, now_nanos);
        if self.pending_pings.len() > 16 {
            let cutoff = now_nanos.saturating_sub(PENDING_PING_TTL_NANOS);
            self.pending_pings.retain(|_, sent| *sent >= cutoff);
        }
        (nonce, now_nanos)
    }

    /// Гость: обработать Pong. Возвращает true, если замер принят.
    pub fn handle_pong(
        &mut self,
        now_nanos: i64,
        nonce: u64,
        host_received_at_nanos: i64,
        host_sent_at_nanos: i64,
    ) -> bool {
        let Some(sent_at) = self.pending_pings.remove(&nonce) else {
            return false;
        };
        let offset = ((host_received_at_nanos as i128 - sent_at as i128)
            + (host_sent_at_nanos as i128 - now_nanos as i128))
            / 2;
        self.offsets
            .add(offset.clamp(i64::MIN as i128, i64::MAX as i128) as i64);
        self.pong_count += 1;
        true
    }

    pub fn on_anchor(&mut self, now_nanos: i64, anchor: Anchor) -> bool {
        if self.is_host {
            return false;
        }
        if !(0..=MAX_POSITION_MS).contains(&anchor.position_ms) {
            return false;
        }
        self.anchor_received_at_nanos = Some(now_nanos);
        self.anchor = Some(anchor);
        true
    }

    /// Гость сам перемотал/поставил паузу: старый якорь больше не тянет плеер назад.
    pub fn note_local_change(&mut self, now_nanos: i64) {
        self.local_change_at_nanos = Some(now_nanos);
    }

    pub fn anchor_is_fresh(&self) -> bool {
        match (
            self.anchor,
            self.anchor_received_at_nanos,
            self.local_change_at_nanos,
        ) {
            (Some(_), Some(received), Some(local)) => received > local,
            (Some(_), Some(_), None) => true,
            _ => false,
        }
    }

    pub fn offset_ms(&self) -> Option<i64> {
        self.offsets.offset_nanos().map(|nanos| nanos / 1_000_000)
    }

    pub fn pong_count(&self) -> u64 {
        self.pong_count
    }

    pub fn sample_count(&self) -> usize {
        self.offsets.sample_count()
    }

    pub fn remote_anchor(&self) -> Option<Anchor> {
        self.anchor
    }

    pub fn target_for(&self, now_nanos: i64) -> Option<i64> {
        if self.is_host {
            return None;
        }
        if !self.anchor_is_fresh() {
            return None;
        }
        let anchor = self.anchor?;
        let audio = self
            .audio_offset_ms
            .clamp(-MAX_POSITION_MS, MAX_POSITION_MS);
        let base = anchor.position_ms.clamp(0, MAX_POSITION_MS);
        if anchor.playing {
            if self.background_paused {
                return Some((base + audio).clamp(0, MAX_POSITION_MS));
            }
            let offset = self.offsets.offset_nanos()?;
            let delta = (now_nanos as i128 + offset as i128) - anchor.host_time_nanos as i128;
            let elapsed_ms =
                (delta / 1_000_000).clamp(-MAX_POSITION_MS as i128, MAX_POSITION_MS as i128) as i64;
            Some((base + elapsed_ms + audio).clamp(0, MAX_POSITION_MS))
        } else {
            Some((base + audio).clamp(0, MAX_POSITION_MS))
        }
    }

    pub fn error_ms_for(&self, now_nanos: i64, current_position_ms: i64) -> Option<i64> {
        let target = self.target_for(now_nanos)?;
        Some(target - current_position_ms)
    }

    pub fn correction_for(
        &mut self,
        now_nanos: i64,
        current_position_ms: i64,
    ) -> Option<Correction> {
        let target = self.target_for(now_nanos)?;
        let error = target - current_position_ms;
        if self.power_saving && error.abs() < POWER_SAVE_DEAD_ZONE_MS {
            return None;
        }
        let playing = self.anchor?.playing;
        if !playing {
            return match self.drift.decide(error) {
                DriftDecision::Keep => None,
                _ => Some(Correction {
                    seek_to_ms: Some(target),
                    speed: None,
                }),
            };
        }
        match self.drift.decide(error) {
            DriftDecision::Keep => None,
            DriftDecision::Seek => Some(Correction {
                seek_to_ms: Some(target),
                speed: None,
            }),
            DriftDecision::AdjustSpeed(speed) => Some(Correction {
                seek_to_ms: None,
                speed: Some(speed),
            }),
        }
    }

    pub fn reset(&mut self) {
        self.offsets.reset();
        self.anchor = None;
        self.anchor_received_at_nanos = None;
        self.local_change_at_nanos = None;
        self.pending_pings.clear();
    }
}

/// Текст команды гостя хосту — для подписи и отправки.
pub fn command_action(action: PlaybackAction, position_ms: i64) -> Option<(PlaybackAction, i64)> {
    if (0..=MAX_POSITION_MS).contains(&position_ms) {
        Some((action, position_ms))
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn median_filters_single_slow_sample() {
        let mut estimator = ClockOffsetEstimator::new(8);
        assert_eq!(estimator.offset_nanos(), None);
        for sample in [100, 102, 101, 5_000] {
            estimator.add(sample);
        }
        assert_eq!(estimator.offset_nanos(), Some(102));
        assert_eq!(estimator.sample_count(), 4);
        for sample in 0..20 {
            estimator.add(sample);
        }
        assert_eq!(estimator.sample_count(), 8);
    }

    #[test]
    fn drift_policy_thresholds() {
        let drift = DriftController::default();
        assert_eq!(drift.decide(0), DriftDecision::Keep);
        assert_eq!(drift.decide(39), DriftDecision::Keep);
        assert_eq!(drift.decide(-39), DriftDecision::Keep);
        assert_eq!(drift.decide(121), DriftDecision::Seek);
        assert_eq!(drift.decide(-121), DriftDecision::Seek);
        match drift.decide(80) {
            DriftDecision::AdjustSpeed(speed) => {
                assert!(speed > 1.0 && speed <= 1.05);
            }
            other => panic!("unexpected {other:?}"),
        }
    }

    #[test]
    fn guest_computes_target_from_anchor_and_offset() {
        let mut sync = SyncCore::new(false);
        // Часы хоста на 1 секунду впереди локальных.
        let host_ahead = 1_000_000_000i64;
        let local_send = 10_000_000_000i64;
        let (nonce, _sent_at) = sync.next_ping(local_send);
        // Хост получил через 10 мс, ответил сразу, гость получил через 20 мс.
        let host_received = local_send + 10_000_000 + host_ahead;
        let host_sent = host_received;
        let local_receive = local_send + 20_000_000;
        assert!(sync.handle_pong(local_receive, nonce, host_received, host_sent));
        assert_eq!(sync.pong_count(), 1);
        assert_eq!(sync.offset_ms(), Some(1000));

        // Якорь: в hostTime=20s хост был на позиции 5s, играет.
        let local_now = 20_000_000_000i64 - host_ahead; // локальное время, когда у хоста 20s
        assert!(sync.on_anchor(
            local_now,
            Anchor {
                position_ms: 5_000,
                host_time_nanos: 20_000_000_000,
                playing: true,
            }
        ));
        // Спустя 2 секунды по локальным часам цель — 7 секунд.
        let target = sync.target_for(local_now + 2_000_000_000).unwrap();
        assert_eq!(target, 7_000);
        assert_eq!(
            sync.error_ms_for(local_now + 2_000_000_000, 6_900),
            Some(100)
        );
    }

    #[test]
    fn paused_anchor_works_without_pong_late_join() {
        let mut sync = SyncCore::new(false);
        assert!(sync.on_anchor(
            1_000,
            Anchor {
                position_ms: 42_000,
                host_time_nanos: 999_999,
                playing: false,
            }
        ));
        assert_eq!(sync.target_for(1_000_000_000), Some(42_000));
        assert_eq!(
            sync.correction_for(1_000_000_000, 42_010),
            None,
            "10 мс — мёртвая зона"
        );
        assert_eq!(
            sync.correction_for(1_000_000_000, 40_000)
                .unwrap()
                .seek_to_ms,
            Some(42_000)
        );
    }

    #[test]
    fn local_change_and_background_pause_are_respected() {
        let mut sync = SyncCore::new(false);
        sync.on_anchor(
            10,
            Anchor {
                position_ms: 1000,
                host_time_nanos: 10,
                playing: true,
            },
        );
        assert!(sync.anchor_is_fresh());
        sync.note_local_change(20);
        assert!(!sync.anchor_is_fresh());
        assert!(sync.target_for(30).is_none());

        sync.on_anchor(
            40,
            Anchor {
                position_ms: 2000,
                host_time_nanos: 40,
                playing: true,
            },
        );
        assert!(sync.anchor_is_fresh());
        sync.background_paused = true;
        assert_eq!(sync.target_for(1_000_040).unwrap(), 2000);
    }

    #[test]
    fn host_ignores_guest_state() {
        let mut sync = SyncCore::new(true);
        assert!(!sync.on_anchor(
            0,
            Anchor {
                position_ms: 0,
                host_time_nanos: 0,
                playing: true
            }
        ));
        assert!(sync.target_for(0).is_none());
        assert!(sync.correction_for(0, 0).is_none());
    }

    #[test]
    fn late_pong_for_unknown_nonce_ignored() {
        let mut sync = SyncCore::new(false);
        assert!(!sync.handle_pong(100, 55, 1, 2));
        assert_eq!(sync.sample_count(), 0);
    }
}
