# Аудит гигиены тестов 13.12.2026

Цель — отделить тесты, которым нужен реальный ввод-вывод, и перевести
остальные на общий `TestCoroutineScheduler`, управляемые диспетчеры и
ожидание наблюдаемых событий.

## Сокет-тесты (реальное время по природе)

| Тест | Причина |
|---|---|
| `connect/ConnectionManagerTest` | реальные TCP-сокеты на loopback, `Dispatchers.Default`, опрос `delay(20)` |
| `connect/MultiUserIntegrationTest` | реальные TCP-сокеты, `System.currentTimeMillis()` |
| `net/TcpServerTest` | `java.net.Socket` и реальный bind |

Эти тесты остаются на реальном времени; общий виртуальный планировщик
к ним не применяется.

## Без сокетов, но на реальных диспетчерах

| Тест | Что используется | Что мешает виртуальному времени |
|---|---|---|
| `chat/ChatRepositoryTest` (16 тестов после базовых) | `Dispatchers.setMain(Default)`, реальный `CoroutineScope(Default)`, опрос `delay(10/20)`, `withTimeout(5–10 с)` | `MessageStore.load/save` синхронный; два теста блокируют его `CountDownLatch` |
| `data/HistoryRecoveryTest` (6) | тот же шаблон, `CountDownLatch`, реальный IO | намеренно проверяет порядок записи и отмену на блокирующем writer |
| `data/RoomHistoryRepositoryTest` (2) | `runBlocking`, `withTimeout` | реальные файлы и IO-актор |
| `media/RemoteControlGuardTest` | `Thread.sleep(900)` | проверка окна подавления по системным часам |
| `ui/util/FormattersTest` | `System.currentTimeMillis()` | относительное время |

## Порядок миграции

1. Вынести общий хелпер: один `TestCoroutineScheduler` на тест, `Main`
   через `StandardTestDispatcher(testScheduler)`, `storageDispatcher` —
   тестовый там, где нет блокирующего I/O.
2. В `ChatRepositoryTest` заменить опросы вида
   `while (...) delay(20)` на `repository.messages.first { ... }` и
   `repository.unread.first { ... }`; ограничение — `withTimeout` только
   как предел внешнего I/O.
3. Два теста с `CountDownLatch` внутри `load` оставить на реальном IO,
   пометив их отдельно: блокирующий store — это тестовый шов.
4. В `HistoryRecoveryTest` оставить реальный IO для сценариев отмены
   записи; остальные проверки перевести на виртуальный планировщик.
5. После каждого шага — профильный запуск, затем весь unit-набор;
   `ConnectionManagerTest` и `MultiUserIntegrationTest` запускать отдельно.

## Выполнено 13.12.2026

Добавлен `app/src/test/java/dev/trainchat/test/TestDispatchers.kt`:
`installMainDispatcher()` создаёт `StandardTestDispatcher(testScheduler)` и
ставит его на `Dispatchers.Main`, поэтому Main, `storageDispatcher` и
`backgroundScope` работают по одному виртуальному планировщику.

- `ChatRepositoryTest`: 12 тестов переведены с `runBlocking` +
  `Dispatchers.Default` на `runTest`; опросы `while (...) delay(10/20)`
  заменены `runCurrent()` и `advanceTimeBy()`.
- `HistoryRecoveryTest`: `checkFailedSwitch` (оба теста ошибок записи и
  шифрования) переведён на `runTest`; реальный IO сохранён для сценариев
  отмены записи и очистки.
- На реальном времени оставлены и отмечены комментариями три теста
  `ChatRepositoryTest` (блокирующий `load`/`save`, затвор нарезки) и пять
  тестов `HistoryRecoveryTest` (блокирующий writer/clear). Это тестовые швы,
  а не внешний ввод-вывод приложения.
- Сокет-тесты из верхней таблицы не менялись.

Проверка: `:app:testDebugUnitTest` — 417 тестов, 0 failures/errors/skipped;
`:app:ktlintCheck` и `:app:detekt` зелёные. Отдельное наблюдение: одиночный
`advanceUntilIdle()` не запускал `requestFlush`-задачу в `backgroundScope`,
поэтому в тесте `close flushes last message...` используется `runCurrent()`.
