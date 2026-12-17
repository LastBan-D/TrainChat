## Что сделано

<!-- Кратко: какие дефекты исправлены / что добавлено. Ссылка на задачу или план. -->

## Как проверено

<!-- Какие проверки прогнаны и с каким результатом. -->

- [ ] (только для Kotlin 2.4.x) `:app:testDebugUnitTest` — зелёные
- [ ] (только для Kotlin 2.4.x) `:app:lintDebug` — 0 errors
- [ ] (только для Kotlin 2.4.x) `:app:assembleDebug` — собирается
- [ ] `cargo fmt --all -- --check` — без расхождений
- [ ] `cargo clippy --workspace --all-targets -- -D warnings` — 0 warnings
- [ ] `cargo test --locked --workspace` — зелёные, `Cargo.lock` актуален
- [ ] `scripts/build-android.sh debug` — APK собирается

## Чек-лист

- [ ] Коммиты с обязательным префиксом (`fix:`/`docs:`/`test:`/`ci:`), см. [CONTRIBUTING.md](https://github.com/LastBan-D/TrainChat/blob/master/CONTRIBUTING.md)
- [ ] Зависимости не менялись **или** обновлены `*.lockfile` и `gradle/verification-metadata.xml`
- [ ] `keystore.properties`, `*.jks` и другие секреты не попали в диф
- [ ] Документация (README/CHANGELOG/заметки релиза) обновлена, если меняется поведение
