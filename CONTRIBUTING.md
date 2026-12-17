# Участие в разработке TrainChat

Спасибо за интерес к проекту! Здесь — короткие правила для контрибьюторов.

## Окружение

> Значения ниже относятся к историческому Kotlin-стеку 2.4.x. Для
> Rust-ветки 3.0.0: JDK 21, NDK `28.2.13676358`, platform `android-36`,
> build-tools `37.0.0` (см. раздел «Rust-ветка (3.0.0)»).

- **JDK 21+** (локально проверено на JBR 25; CI использует Temurin 21).
- Android SDK 37.1 (`compileSdk 37`, minor 1), `targetSdk 36`, `minSdk 31`.
- Подробности установки — в [SETUP.md](SETUP.md).

## Сборка, тесты, lint (историческое, Kotlin 2.4.x)

> Раздел остаётся для поддержки старой ветки. Для Rust-ветки 3.0.0
> используйте раздел «Rust-ветка (3.0.0)» ниже.

Перед каждым коммитом прогните (из корня репозитория):

```powershell
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:lintDebug
.\gradlew.bat :app:ktlintCheck
.\gradlew.bat :app:detekt
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease
```

- тесты должны быть зелёные: 0 failures, 0 errors;
- lint — 0 errors; новые предупреждения не добавляются;
- ktlint и detekt — без новых нарушений;
- `assembleRelease` проверяет R8 и подпись на временном ключе в CI, локально
  нужен `keystore.properties` (см. `RELEASE.md`).

## Rust-ветка (3.0.0)

Актуальный стек — Rust + Slint в `crates/` и отдельный Gradle-проект в
`android/`. Перед коммитом в `rust-rewrite` прогните (из корня репозитория,
bash):

```bash
cargo fmt --all -- --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --locked --workspace
bash scripts/build-android.sh debug
```

- `cargo test --locked` не даёт незаметно изменить `Cargo.lock`; после
  обновления зависимостей зафиксируйте его в том же коммите.
- Для сборки APK нужны JDK 21, NDK `28.2.13676358`, platform `android-36`,
  build-tools `37.0.0`, `cargo-ndk` и таргеты
  `aarch64-linux-android`/`x86_64-linux-android` (подробности — в
  `docs/rust-rewrite-migration-plan.md`, задачи CI-01/CI-05/CI-08).
- Готовый APK — в `android/app/build/outputs/apk/`; те же шаги выполняет
  `.github/workflows/rust-ci.yml`.

План переноса и статус задач — в
[docs/rust-rewrite-migration-plan.md](docs/rust-rewrite-migration-plan.md).

## Проверки CI

Пять workflow запускаются по разным правилам; сверяйте их с YAML, а не с
описанием в старых заметках.

| Workflow | Файл | Триггеры |
|---|---|---|
| CI | `.github/workflows/ci.yml` | push в `master` и `feature/**`; любой pull request |
| Rust CI | `.github/workflows/rust-ci.yml` | push в `master`, `rust-rewrite`, `feature/**`, `fix/**`, `ci/**`, `docs/**`; любой pull request |
| Dependency Review | `.github/workflows/dependency-review.yml` | любой pull request |
| CodeQL | `.github/workflows/codeql.yml` | push и pull request в `master`; расписание по понедельникам 05:27 UTC |
| Verify release tag | `.github/workflows/verify-tag.yml` | push тега `v*`; событие `release: published` (проверка production-подписи опубликованного APK) |

Ветки `plan/**` не покрыты push-триггерами: их проверяет только PR.
Изменение триггеров или семейств веток согласуется с владельцем и
`PLAN.md`, а не делается обычной правкой документации. CodeQL сейчас не
анализирует Kotlin 2.5.0 — это внешний блокер (github/codeql#23167),
обязательные проверки из-за него не отключаются.

## Правила коммитов

Префикс темы — обязательный, из набора:

- `fix:` — исправление дефекта;
- `docs:` — только документация (README, PLAN, CHANGELOG, заметки релизов);
- `test:` — только тесты;
- `ci:` — только CI/workflow/метаданные сборки.

Примеры: `fix: карантин истории больше не воскрешает файл после очистки`,
`docs: даты к записям 2.3.2/2.3.3 в CHANGELOG`.

Смысловая часть — по-русски, одной строку, без «WIP» в master.

## Pull request

В описании PR укажите:

- что изменено и почему (ссылка на задачу/разбор в `PLAN.md` или на ревью);
- какие проверки прогнаны (тесты, lint, assembleDebug — с результатом);
- если меняется протокол или формат истории — как обеспечена
  совместимость со старыми версиями;
- если меняются зависимости — обновлены ли `*.lockfile` и
  `gradle/verification-metadata.xml` (иначе сборка на чистой машине
  падает; см. `RELEASE.md`).

## Чего нельзя коммитить

- `keystore.properties` и `*.jks` — ключи подписи release; в git идёт
  только `keystore.properties.example` с плейсхолдерами;
- `local.properties`, `.env*`, ключи (`*.p12`, `*.pem`, `*.key`),
  `*.hprof` — всё уже в `.gitignore`;
- APK/AAB и каталоги `build/`/`dist/`.

## Лицензия

Контрибуции принимаются на условиях [MIT](LICENSE).
