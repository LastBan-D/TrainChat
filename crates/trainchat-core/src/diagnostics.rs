//! Кольцевой журнал диагностики с редактированием сетевых адресов.
//!
//! В отличие от старого `DiagnosticsLog` здесь нет regex на каждое событие:
//! токен сначала проверяется дешёвыми признаками (`:`/`.`), и только
//! похожие на адрес пытаются распарситься как `IpAddr`.

use std::collections::VecDeque;
use std::net::IpAddr;
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LogLevel {
    Info,
    Warn,
    Error,
}

impl LogLevel {
    pub fn as_str(self) -> &'static str {
        match self {
            LogLevel::Info => "INFO",
            LogLevel::Warn => "WARN",
            LogLevel::Error => "ERROR",
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct LogEntry {
    pub timestamp_millis: i64,
    pub level: LogLevel,
    pub message: String,
}

/// Заменяет IPv4/IPv6-литералы на `[redacted]`, сохраняя остальной текст.
pub fn redact_addresses(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut first = true;
    for token in input.split_whitespace() {
        if !first {
            out.push(' ');
        }
        first = false;
        let (leading, core, trailing) = split_punctuation(token);
        if core.contains(':') || core.contains('.') {
            let trimmed = core.trim_end_matches('.');
            let trailing_dot = core.len() - trimmed.len();
            if trimmed.parse::<IpAddr>().is_ok() {
                out.push_str(leading);
                out.push_str("[redacted]");
                for _ in 0..trailing_dot {
                    out.push('.');
                }
                out.push_str(trailing);
                continue;
            }
            if let Some((host, port)) = trimmed.rsplit_once(':')
                && !host.is_empty()
                && !port.is_empty()
                && port.chars().all(|c| c.is_ascii_digit())
                && host.parse::<IpAddr>().is_ok()
            {
                out.push_str(leading);
                out.push_str("[redacted]:");
                out.push_str(port);
                out.push_str(trailing);
                continue;
            }
        }
        out.push_str(leading);
        out.push_str(core);
        out.push_str(trailing);
    }
    out
}

/// Redacts addresses and collapses control characters before text enters the
/// ring buffer. This prevents newline injection from making one event look
/// like several entries in both the UI and exported ACTION_SEND content.
pub fn sanitize_diagnostic_message(input: &str) -> String {
    let redacted = redact_addresses(input);
    redacted.split_whitespace().collect::<Vec<_>>().join(" ")
}

fn split_punctuation(token: &str) -> (&str, &str, &str) {
    let leading_end = token
        .char_indices()
        .find(|(_, c)| !matches!(c, '(' | '[' | '{' | '"' | '\'' | '<'))
        .map(|(index, _)| index)
        .unwrap_or(token.len());
    let rest = &token[leading_end..];
    let core_end = rest
        .char_indices()
        .rev()
        .find(|(_, c)| !matches!(c, ')' | ']' | '}' | '"' | '\'' | '>' | ',' | ';' | '!'))
        .map(|(index, c)| index + c.len_utf8())
        .unwrap_or(0);
    (&token[..leading_end], &rest[..core_end], &rest[core_end..])
}

pub struct DiagnosticsLog {
    capacity: usize,
    entries: Mutex<VecDeque<LogEntry>>,
}

impl Default for DiagnosticsLog {
    fn default() -> Self {
        Self::new(200)
    }
}

impl DiagnosticsLog {
    pub fn new(capacity: usize) -> Self {
        Self {
            capacity: capacity.max(1),
            entries: Mutex::new(VecDeque::new()),
        }
    }

    pub fn add(&self, level: LogLevel, message: &str) {
        self.add_at(level, message, now_millis());
    }

    pub fn add_at(&self, level: LogLevel, message: &str, timestamp_millis: i64) {
        let entry = LogEntry {
            timestamp_millis,
            level,
            message: sanitize_diagnostic_message(message),
        };
        let mut guard = self
            .entries
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.push_back(entry);
        while guard.len() > self.capacity {
            guard.pop_front();
        }
    }

    pub fn entries(&self) -> Vec<LogEntry> {
        let guard = self
            .entries
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.iter().cloned().collect()
    }

    pub fn len(&self) -> usize {
        let guard = self
            .entries
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.len()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    pub fn clear(&self) {
        let mut guard = self
            .entries
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.clear();
    }
}

fn now_millis() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis() as i64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn redacts_ipv4_and_ipv6_but_keeps_text() {
        assert_eq!(
            redact_addresses("connect to 192.168.43.1:8988, please"),
            "connect to [redacted]:8988, please"
        );
        assert_eq!(
            redact_addresses("host fe80::1ff:fe23:4567:890a ok"),
            "host [redacted] ok"
        );
        assert_eq!(
            redact_addresses("from ::ffff:192.168.1.1."),
            "from [redacted]."
        );
        assert_eq!(
            redact_addresses("version 2.4.1, time 12:30, room abcd1234"),
            "version 2.4.1, time 12:30, room abcd1234"
        );
        assert_eq!(redact_addresses("(10.0.0.1)"), "([redacted])");
    }

    #[test]
    fn ring_buffer_keeps_last_entries() {
        let log = DiagnosticsLog::new(3);
        log.add_at(LogLevel::Info, "one 10.0.0.1", 1);
        log.add_at(LogLevel::Warn, "two", 2);
        log.add_at(LogLevel::Error, "three", 3);
        log.add_at(LogLevel::Info, "four", 4);
        let entries = log.entries();
        assert_eq!(entries.len(), 3);
        assert_eq!(entries[0].message, "two");
        assert_eq!(entries[2].message, "four");
        assert_eq!(entries[1].level, LogLevel::Error);
        log.clear();
        assert!(log.is_empty());
    }

    #[test]
    fn sanitizes_addresses_and_newlines_before_buffering() {
        let log = DiagnosticsLog::new(4);
        log.add_at(LogLevel::Warn, "peer 192.168.43.1:8988\r\nPSK_MARKER", 7);
        let entries = log.entries();
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].message, "peer [redacted]:8988 PSK_MARKER");
    }
}
