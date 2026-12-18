//! B04: чистая модель жизненного цикла сессии `AppController`.
//!
//! Модель не зависит от Slint: она решает, какое сейчас состояние сессии,
//! можно ли применить событие (поколение/комната/закрытое окно) и какие
//! эффекты при этом допустимы. Побочные действия (Store, Platform,
//! уведомления, обновление UI) выполняются только после `Decision::apply`.

use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};

/// Состояние сессии в терминах плана B04.1.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SessionPhase {
    /// Сессии нет (старт приложения, после отказа восстановления).
    Idle,
    /// Запущена комната-хост.
    Hosting,
    /// Идёт подключение гостем.
    Joining,
    /// Подключение подтверждено (`PeerJoined`).
    Connected,
    /// Восстановление последней сохранённой комнаты.
    Restoring,
    /// Сессия остановлена пользователем/закрытием окна.
    Left,
}

impl SessionPhase {
    /// Активна ли сессия (события движка/комнаты ещё могут применяться).
    pub fn is_active(self) -> bool {
        matches!(
            self,
            Self::Hosting | Self::Joining | Self::Connected | Self::Restoring
        )
    }
}

/// Область действия события для решения о применении.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum EventScope<'a> {
    /// Событие движка с поколением сессии (`AppEvent::Session`).
    Session { epoch: u64 },
    /// Событие комнаты: только для активной сессии и только для её комнаты.
    Room {
        event_room: &'a str,
        current_room: &'a str,
    },
    /// Глобальное событие (лог, тост), не привязанное к комнате.
    Global,
}

/// Причина, по которой событие отброшено без побочных эффектов.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SkipReason {
    Closed,
    Inactive,
    StaleEpoch,
    WrongRoom,
}

/// Эффекты, которые контроллер должен выполнить для принятого события.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ControllerEffect {
    /// Применить событие к состоянию комнаты и UI.
    ApplyEvent,
    /// При переходе в `Connected` первый принятый `PeerJoined`.
    MarkConnected,
    /// Собеседник отключился, сессия вернулась в `Hosting`/`Joining`.
    MarkDisconnected,
}

/// Решение модели: применять ли событие, какое состояние дальше и какие
/// эффекты выполнить. Для отклонённого события список эффектов пуст.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Decision {
    pub apply: bool,
    pub next_phase: Option<SessionPhase>,
    pub effects: Vec<ControllerEffect>,
    pub skip: Option<SkipReason>,
}

impl Decision {
    fn apply(effects: Vec<ControllerEffect>) -> Self {
        Self {
            apply: true,
            next_phase: None,
            effects,
            skip: None,
        }
    }

    fn skip(reason: SkipReason) -> Self {
        Self {
            apply: false,
            next_phase: None,
            effects: Vec::new(),
            skip: Some(reason),
        }
    }
}

/// Поколение запущенной сессии (для сверки событий движка).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SessionTicket {
    pub epoch: u64,
    pub room_id: String,
}

/// Состояние жизненного цикла сессии и общий счётчик поколений.
///
/// `epoch` — тот же `Arc<AtomicU64>`, который читает фоновая задача-форвардер
/// событий, поэтому смена поколения синхронно отсекает старые события.
#[derive(Debug)]
pub struct SessionLifecycle {
    epoch: Arc<AtomicU64>,
    phase: SessionPhase,
    /// Фаза, в которую нужно вернуться после `PeerLeft`: `Hosting` или
    /// `Joining` в зависимости от роли запущенной сессии.
    base_phase: SessionPhase,
    closed: bool,
}

impl Default for SessionLifecycle {
    fn default() -> Self {
        Self::new()
    }
}

impl SessionLifecycle {
    pub fn new() -> Self {
        Self {
            epoch: Arc::new(AtomicU64::new(0)),
            phase: SessionPhase::Idle,
            base_phase: SessionPhase::Idle,
            closed: false,
        }
    }

    /// Общий счётчик поколений для гейта в фоновой задаче событий.
    pub fn epoch_handle(&self) -> Arc<AtomicU64> {
        self.epoch.clone()
    }

    pub fn epoch(&self) -> u64 {
        self.epoch.load(Ordering::SeqCst)
    }

    pub fn phase(&self) -> SessionPhase {
        self.phase
    }

    pub fn is_closed(&self) -> bool {
        self.closed
    }

    pub fn is_active(&self) -> bool {
        self.phase.is_active()
    }

    fn next_epoch(&mut self) -> u64 {
        self.epoch.fetch_add(1, Ordering::SeqCst) + 1
    }

    /// Запуск комнаты-хоста: новое поколение, фаза `Hosting`.
    /// После `close_window` запуск невозможен (терминальное закрытие).
    pub fn start_host(&mut self, room_id: &str) -> Option<SessionTicket> {
        if self.closed {
            return None;
        }
        self.phase = SessionPhase::Hosting;
        self.base_phase = SessionPhase::Hosting;
        Some(SessionTicket {
            epoch: self.next_epoch(),
            room_id: room_id.to_string(),
        })
    }

    /// Подключение гостем: новое поколение, фаза `Joining`.
    /// После `close_window` запуск невозможен.
    pub fn start_join(&mut self, room_id: &str) -> Option<SessionTicket> {
        if self.closed {
            return None;
        }
        self.phase = SessionPhase::Joining;
        self.base_phase = SessionPhase::Joining;
        Some(SessionTicket {
            epoch: self.next_epoch(),
            room_id: room_id.to_string(),
        })
    }

    /// Начало восстановления сохранённой комнаты: новое поколение, фаза
    /// `Restoring`. Следующий `start_host`/`start_join` переведёт в рабочую
    /// фазу; если восстанавливать нечего, `finish_restore` вернёт `Idle`.
    pub fn begin_restore(&mut self) {
        if self.closed {
            return;
        }
        self.phase = SessionPhase::Restoring;
        self.next_epoch();
    }

    /// Завершение восстановления без запущенной сессии.
    pub fn finish_restore(&mut self) -> bool {
        if self.phase != SessionPhase::Restoring {
            return false;
        }
        self.phase = SessionPhase::Idle;
        true
    }

    /// Остановка сессии (выход, смена комнаты, закрытие окна). Инвалидирует
    /// текущее поколение и запрещает события до следующего запуска.
    pub fn leave(&mut self) -> bool {
        let was_active = self.phase.is_active();
        self.next_epoch();
        self.phase = SessionPhase::Left;
        was_active
    }

    /// Инвалидация без активной сессии (например, сброс всех комнат).
    pub fn invalidate(&mut self) {
        self.next_epoch();
        self.phase = SessionPhase::Left;
    }

    /// Закрытие окна приложения: все последующие события отбрасываются.
    pub fn close_window(&mut self) {
        self.closed = true;
        self.next_epoch();
        self.phase = SessionPhase::Left;
    }

    /// Решение по событию без изменения состояния.
    pub fn decide(&self, scope: EventScope<'_>) -> Decision {
        if self.is_closed() {
            return Decision::skip(SkipReason::Closed);
        }
        match scope {
            EventScope::Session { epoch } => {
                if !self.is_active() || epoch != self.epoch() {
                    Decision::skip(SkipReason::StaleEpoch)
                } else {
                    Decision::apply(vec![ControllerEffect::ApplyEvent])
                }
            }
            EventScope::Room {
                event_room,
                current_room,
            } => {
                if !self.is_active() {
                    Decision::skip(SkipReason::Inactive)
                } else if current_room.is_empty() || event_room != current_room {
                    Decision::skip(SkipReason::WrongRoom)
                } else {
                    Decision::apply(vec![ControllerEffect::ApplyEvent])
                }
            }
            EventScope::Global => Decision::apply(vec![ControllerEffect::ApplyEvent]),
        }
    }

    /// `PeerJoined` — единственный путь перехода в `Connected`. Повторное
    /// событие той же комнаты/поколения применяется, но не даёт лишнего
    /// перехода (`MarkConnected` только при смене фазы).
    pub fn on_peer_joined(&mut self, scope: EventScope<'_>) -> Decision {
        let mut decision = self.decide(scope);
        if !decision.apply {
            return decision;
        }
        let changed = self.phase != SessionPhase::Connected;
        self.phase = SessionPhase::Connected;
        decision.next_phase = Some(self.phase);
        if changed {
            decision.effects.push(ControllerEffect::MarkConnected);
        }
        decision
    }

    /// `PeerLeft` возвращает сессию из `Connected` в исходную фазу
    /// (`Hosting`/`Joining`). Следующий `PeerJoined` снова даёт
    /// `MarkConnected`; повторный `PeerLeft` без подключения безопасен.
    pub fn on_peer_left(&mut self, scope: EventScope<'_>) -> Decision {
        let mut decision = self.decide(scope);
        if !decision.apply {
            return decision;
        }
        if self.phase == SessionPhase::Connected {
            self.phase = self.base_phase;
            decision.effects.push(ControllerEffect::MarkDisconnected);
        }
        decision.next_phase = Some(self.phase);
        decision
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lifecycle_covers_idle_hosting_joining_connected_restoring_and_left() {
        let mut lifecycle = SessionLifecycle::new();
        assert_eq!(lifecycle.phase(), SessionPhase::Idle);
        assert!(!lifecycle.is_active());
        assert_eq!(
            lifecycle.decide(EventScope::Session { epoch: 0 }).skip,
            Some(SkipReason::StaleEpoch)
        );

        let host = lifecycle.start_host("room-a").unwrap();
        assert_eq!(lifecycle.phase(), SessionPhase::Hosting);
        assert_eq!(host.epoch, 1);

        let joined = lifecycle.on_peer_joined(EventScope::Session { epoch: host.epoch });
        assert!(joined.apply);
        assert_eq!(joined.next_phase, Some(SessionPhase::Connected));
        assert_eq!(lifecycle.phase(), SessionPhase::Connected);
        assert_eq!(
            joined.effects,
            vec![
                ControllerEffect::ApplyEvent,
                ControllerEffect::MarkConnected
            ]
        );
        // Уход собеседника возвращает в Hosting; следующий PeerJoined снова
        // даёт переход в Connected + MarkConnected.
        let left = lifecycle.on_peer_left(EventScope::Session { epoch: host.epoch });
        assert!(left.apply);
        assert_eq!(left.next_phase, Some(SessionPhase::Hosting));
        assert_eq!(lifecycle.phase(), SessionPhase::Hosting);
        assert_eq!(
            left.effects,
            vec![
                ControllerEffect::ApplyEvent,
                ControllerEffect::MarkDisconnected
            ]
        );
        let repeated_left = lifecycle.on_peer_left(EventScope::Session { epoch: host.epoch });
        assert!(repeated_left.apply);
        assert_eq!(repeated_left.effects, vec![ControllerEffect::ApplyEvent]);
        let rejoined = lifecycle.on_peer_joined(EventScope::Session { epoch: host.epoch });
        assert!(rejoined.effects.contains(&ControllerEffect::MarkConnected));
        assert_eq!(lifecycle.phase(), SessionPhase::Connected);

        let guest = lifecycle.start_join("room-b").unwrap();
        assert_eq!(lifecycle.phase(), SessionPhase::Joining);
        assert_eq!(guest.epoch, host.epoch + 1);

        lifecycle.begin_restore();
        assert_eq!(lifecycle.phase(), SessionPhase::Restoring);
        assert!(lifecycle.finish_restore());
        assert_eq!(lifecycle.phase(), SessionPhase::Idle);

        lifecycle.begin_restore();
        let restored = lifecycle.start_host("room-c").unwrap();
        assert_eq!(lifecycle.phase(), SessionPhase::Hosting);
        assert!(!lifecycle.finish_restore());
        assert!(lifecycle.leave());
        assert_eq!(lifecycle.phase(), SessionPhase::Left);
        assert!(!lifecycle.is_active());
        assert_eq!(
            lifecycle
                .decide(EventScope::Session {
                    epoch: restored.epoch
                })
                .skip,
            Some(SkipReason::StaleEpoch)
        );
    }

    #[test]
    fn lifecycle_rejects_stale_epoch_repeated_apply_after_close() {
        let mut lifecycle = SessionLifecycle::new();
        let a = lifecycle.start_join("room-a").unwrap();
        let b = lifecycle.start_join("room-b").unwrap();
        assert!(b.epoch > a.epoch);
        // Поздний результат комнаты A отброшен.
        let late_a = lifecycle.decide(EventScope::Session { epoch: a.epoch });
        assert!(!late_a.apply);
        assert!(late_a.effects.is_empty());
        assert_eq!(late_a.skip, Some(SkipReason::StaleEpoch));
        // Текущее событие B применяется.
        assert!(
            lifecycle
                .decide(EventScope::Session { epoch: b.epoch })
                .apply
        );
        // Не та комната для комнатного события.
        assert_eq!(
            lifecycle
                .decide(EventScope::Room {
                    event_room: "room-a",
                    current_room: "room-b",
                })
                .skip,
            Some(SkipReason::WrongRoom)
        );
        // Повторный PeerJoined B применяется, но без повторного MarkConnected.
        let first = lifecycle.on_peer_joined(EventScope::Session { epoch: b.epoch });
        let repeat = lifecycle.on_peer_joined(EventScope::Session { epoch: b.epoch });
        assert!(first.effects.contains(&ControllerEffect::MarkConnected));
        assert!(repeat.apply);
        assert_eq!(repeat.next_phase, Some(SessionPhase::Connected));
        assert_eq!(repeat.effects, vec![ControllerEffect::ApplyEvent]);
        // Закрытие окна отбрасывает всё, включая глобальные события.
        lifecycle.close_window();
        for scope in [
            EventScope::Session { epoch: b.epoch },
            EventScope::Room {
                event_room: "room-b",
                current_room: "room-b",
            },
            EventScope::Global,
        ] {
            let decision = lifecycle.decide(scope);
            assert!(!decision.apply);
            assert!(decision.effects.is_empty());
            assert_eq!(decision.skip, Some(SkipReason::Closed));
        }
        // Закрытие окна терминально: повторный запуск/восстановление не
        // открывают lifecycle снова.
        assert!(lifecycle.start_host("room-c").is_none());
        assert!(lifecycle.start_join("room-c").is_none());
        lifecycle.begin_restore();
        assert_eq!(lifecycle.phase(), SessionPhase::Left);
        assert!(lifecycle.is_closed());
    }
}
