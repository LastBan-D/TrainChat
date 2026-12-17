# TrainChat 3.0.0 (Rust) — JNI-аудит чек-лист (PLAT-03)

> Дата: 17.12.2026 (по итогам SEC-01-2/4). Проверено статически; runtime —
> TEST-06 на устройстве.

| Пункт | Состояние | Где |
|---|---|---|
| Проверка и очистка JNI-исключений после каждого вызова | ✅ централизованно в `with_env` (`exception_check` → describe → clear, fail-closed) | `platform/android.rs` |
| Local refs: `with_local_frame(32)` на долгоживущих потоках | ✅ | `AndroidJni`, `attach_current_thread_permanently` |
| Глобальные ссылки не текут (нет `NewGlobalRef` без пары `DeleteGlobalRef` в hot-path) | ✅ (JNI-вызовы статичны, глобалок не создают) | `platform/android.rs` |
| Keystore-отказ = fail-closed, без файлового fallback на Android | ✅ `AndroidPlatform::new -> Result`, файловые ключи только на десктопе (`cfg(not(android))`) | `platform/mod.rs`, `android_entry.rs` |
| Исключения в колбэках Java→Rust не уходят в главный поток | ✅ очищение в `nativeOn*` колбэках, включая early-return видео | `android_entry.rs` |
| Приватные ключи не покидают Keystore (sign/wrap — только через мост) | ✅; унаследованный открытый at-rest ключ мигрируется одноразово с удалением оригинала | `NativeBridge.java` |
| Parcelable/URI из SAF валидируются (лимит размера фото 25 МБ) | ✅ в `NativeBridge` | `NativeBridge.java` |
| `FLAG_SECURE`/sensitive clipboard | ✅ (см. SEC-04) | `NativeBridge.java` |

Остаточный runtime-риск: round-trip «Java бросает → Rust чистит → следующий
вызов работает» и инвалидация Keystore требуют device-тестов (TEST-06).
