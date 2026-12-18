# Матрица переноса тестов TrainChat

Срез `51d491d` · [план A06](../rust-rewrite-migration-plan.md). У 75 наборов JVM указано число выполненных тестов из XML `:app:testDebugUnitTest`. Суммарно 513, пропусков и падений нет. В первых пяти строках указано число аннотаций `@Test` для Android, эти 16 тестов на устройстве не запускались. Три файла поддерживают окружение.

Последняя колонка пока открыта. Указанный ID задаёт место переноса. Для закрытия вписать конкретные тесты Rust/Android и ссылку на результат или основание исключения по D-03/D-04. Разделить строку, если методы проверяют разные сценарии. Для legacy-истории проверить отказ от импорта и сохранность данных 2.x. Перед удалением старого дерева заменить относительные ссылки на ссылки на этот SHA.

| Файл Kotlin | Тестов | Куда переносить | Эквивалент и доказательство |
|---|---:|---|---|
| [MainActivitySmokeTest](../../app/src/androidTest/java/dev/trainchat/MainActivitySmokeTest.kt) | 8 на устройстве | B02, B05, B06 | — |
| [MultiRoomHistoryTest](../../app/src/androidTest/java/dev/trainchat/data/MultiRoomHistoryTest.kt) | 3 на устройстве | C01, D07–D09 | — |
| [ReleasedHistoryMigrationTest](../../app/src/androidTest/java/dev/trainchat/data/ReleasedHistoryMigrationTest.kt) | 2 на устройстве | C01–C04, C07 | — |
| [MediaLibraryStoreStrictModeTest](../../app/src/androidTest/java/dev/trainchat/media/MediaLibraryStoreStrictModeTest.kt) | 1 на устройстве | E01–E03 | — |
| [PlaybackControllerReleaseTest](../../app/src/androidTest/java/dev/trainchat/media/PlaybackControllerReleaseTest.kt) | 2 на устройстве | E04, E05, E09 | — |
| [TestTrainChatApplication](../../app/src/test/java/dev/trainchat/TestTrainChatApplication.kt) | фикстура | B01, B04 | — |
| [ChatImageStorageTest](../../app/src/test/java/dev/trainchat/chat/ChatImageStorageTest.kt) | 2 | C01, D07–D09 | — |
| [ChatRepositoryTest](../../app/src/test/java/dev/trainchat/chat/ChatRepositoryTest.kt) | 72 | C01, D07–D09 | — |
| [ChatSessionBoundaryTest](../../app/src/test/java/dev/trainchat/chat/ChatSessionBoundaryTest.kt) | 5 | D07, D09 | — |
| [ChatSigningTest](../../app/src/test/java/dev/trainchat/chat/ChatSigningTest.kt) | 5 | C08, D02 | — |
| [ImageChunkAssemblerTest](../../app/src/test/java/dev/trainchat/chat/ImageChunkAssemblerTest.kt) | 2 | D08, D10 | — |
| [SwitchableTransportRosterTest](../../app/src/test/java/dev/trainchat/chat/SwitchableTransportRosterTest.kt) | 2 | D01, D02 | — |
| [SwitchableTransportTest](../../app/src/test/java/dev/trainchat/chat/SwitchableTransportTest.kt) | 4 | D01, D02 | — |
| [ConnectionFailurePolicyTest](../../app/src/test/java/dev/trainchat/connect/ConnectionFailurePolicyTest.kt) | 2 | D05, D06 | — |
| [ConnectionManagerTest](../../app/src/test/java/dev/trainchat/connect/ConnectionManagerTest.kt) | 27 | B08, D01, D05 | — |
| [MultiUserIntegrationTest](../../app/src/test/java/dev/trainchat/connect/MultiUserIntegrationTest.kt) | 2 | D01, D02 | — |
| [PeerApprovalTest](../../app/src/test/java/dev/trainchat/connect/PeerApprovalTest.kt) | 2 | C06, D03 | — |
| [PreAuthLimiterTest](../../app/src/test/java/dev/trainchat/connect/PreAuthLimiterTest.kt) | 5 | C06, D03 | — |
| [CryptoPrimitivesTest](../../app/src/test/java/dev/trainchat/crypto/CryptoPrimitivesTest.kt) | 4 | C02, C08 | — |
| [DeviceIdentityTest](../../app/src/test/java/dev/trainchat/crypto/DeviceIdentityTest.kt) | 2 | C02, C08 | — |
| [HandshakeTest](../../app/src/test/java/dev/trainchat/crypto/HandshakeTest.kt) | 6 | C02, C08 | — |
| [HkdfTest](../../app/src/test/java/dev/trainchat/crypto/HkdfTest.kt) | 3 | C02, C08 | — |
| [MessageSignerTest](../../app/src/test/java/dev/trainchat/crypto/MessageSignerTest.kt) | 5 | C08, D02 | — |
| [PairingPayloadFuzzTest](../../app/src/test/java/dev/trainchat/crypto/PairingPayloadFuzzTest.kt) | 1 | C07, D10 | — |
| [PairingPayloadTest](../../app/src/test/java/dev/trainchat/crypto/PairingPayloadTest.kt) | 17 | C07, D10 | — |
| [RoomIdTest](../../app/src/test/java/dev/trainchat/crypto/RoomIdTest.kt) | 4 | C02, C08 | — |
| [SecureChannelTest](../../app/src/test/java/dev/trainchat/crypto/SecureChannelTest.kt) | 9 | C02, C08 | — |
| [AtomicFileWriterTest](../../app/src/test/java/dev/trainchat/data/AtomicFileWriterTest.kt) | 1 | C01–C04, C07 | — |
| [EncryptedFileFormatTest](../../app/src/test/java/dev/trainchat/data/EncryptedFileFormatTest.kt) | 7 | C01–C04, C07 | — |
| [HistoryRecoveryTest](../../app/src/test/java/dev/trainchat/data/HistoryRecoveryTest.kt) | 12 | C01–C04, C07 | — |
| [MessageStoreTest](../../app/src/test/java/dev/trainchat/data/MessageStoreTest.kt) | 28 | C01, D07–D09 | — |
| [RoomHistoryRepositoryTest](../../app/src/test/java/dev/trainchat/data/RoomHistoryRepositoryTest.kt) | 27 | C01–C04, C07 | — |
| [SettingsStoreTest](../../app/src/test/java/dev/trainchat/data/SettingsStoreTest.kt) | 8 | C01–C04, C07 | — |
| [BackgroundPausePolicyTest](../../app/src/test/java/dev/trainchat/di/BackgroundPausePolicyTest.kt) | 4 | E04, E05, E09 | — |
| [MovieSelectionCoordinatorTest](../../app/src/test/java/dev/trainchat/di/MovieSelectionCoordinatorTest.kt) | 4 | E02, E05 | — |
| [PersistableUriGrantTest](../../app/src/test/java/dev/trainchat/di/PersistableUriGrantTest.kt) | 2 | E01–E03 | — |
| [SessionRestorePolicyTest](../../app/src/test/java/dev/trainchat/di/SessionRestorePolicyTest.kt) | 8 | B07, F04 | — |
| [DiagnosticsLogTest](../../app/src/test/java/dev/trainchat/diag/DiagnosticsLogTest.kt) | 2 | F08 | — |
| [VirtualPhonesIntegrationTest](../../app/src/test/java/dev/trainchat/integration/VirtualPhonesIntegrationTest.kt) | 4 | B08, D01, D05 | — |
| [ImageCompressorTest](../../app/src/test/java/dev/trainchat/media/ImageCompressorTest.kt) | 2 | D08, D10 | — |
| [MediaLibraryStoreTest](../../app/src/test/java/dev/trainchat/media/MediaLibraryStoreTest.kt) | 13 | E01–E03 | — |
| [MediaPermissionsTest](../../app/src/test/java/dev/trainchat/media/MediaPermissionsTest.kt) | 7 | E01–E03 | — |
| [MediaProbeTest](../../app/src/test/java/dev/trainchat/media/MediaProbeTest.kt) | 1 | E02, E05 | — |
| [MovieLibraryTest](../../app/src/test/java/dev/trainchat/media/MovieLibraryTest.kt) | 7 | E01–E03 | — |
| [MovieMatchTest](../../app/src/test/java/dev/trainchat/media/MovieMatchTest.kt) | 5 | E02, E05 | — |
| [MovieProbeTokensTest](../../app/src/test/java/dev/trainchat/media/MovieProbeTokensTest.kt) | 4 | E02, E05 | — |
| [MovieSelectionResolverTest](../../app/src/test/java/dev/trainchat/media/MovieSelectionResolverTest.kt) | 7 | E02, E05 | — |
| [PlaybackControllerTest](../../app/src/test/java/dev/trainchat/media/PlaybackControllerTest.kt) | 1 | E04, E05, E09 | — |
| [RemoteControlGuardTest](../../app/src/test/java/dev/trainchat/media/RemoteControlGuardTest.kt) | 3 | E04, E05, E09 | — |
| [ShaProbeGuardTest](../../app/src/test/java/dev/trainchat/media/ShaProbeGuardTest.kt) | 4 | E02, E05 | — |
| [RoomSubnetTest](../../app/src/test/java/dev/trainchat/net/RoomSubnetTest.kt) | 3 | D03–D06 | — |
| [TcpServerTest](../../app/src/test/java/dev/trainchat/net/TcpServerTest.kt) | 2 | D03–D06 | — |
| [UdpDiscoveryTest](../../app/src/test/java/dev/trainchat/net/UdpDiscoveryTest.kt) | 7 | D03–D06 | — |
| [WifiPermissionsTest](../../app/src/test/java/dev/trainchat/net/WifiPermissionsTest.kt) | 2 | D03–D06 | — |
| [WifiRetryPolicyTest](../../app/src/test/java/dev/trainchat/net/WifiRetryPolicyTest.kt) | 3 | D05, D06 | — |
| [ChatNotificationCoordinatorTest](../../app/src/test/java/dev/trainchat/notify/ChatNotificationCoordinatorTest.kt) | 1 | F02, G02 | — |
| [ChatNotifierTest](../../app/src/test/java/dev/trainchat/notify/ChatNotifierTest.kt) | 3 | F02, G02 | — |
| [ManifestContractTest](../../app/src/test/java/dev/trainchat/notify/ManifestContractTest.kt) | 3 | F02, G02 | — |
| [NotificationChannelsTest](../../app/src/test/java/dev/trainchat/notify/NotificationChannelsTest.kt) | 3 | F02, G02 | — |
| [ReplyReceiverTest](../../app/src/test/java/dev/trainchat/notify/ReplyReceiverTest.kt) | 3 | F03, F04 | — |
| [SessionActionReceiverLogicTest](../../app/src/test/java/dev/trainchat/notify/SessionActionReceiverLogicTest.kt) | 3 | F02, G02 | — |
| [SessionActionReceiverManifestTest](../../app/src/test/java/dev/trainchat/notify/SessionActionReceiverManifestTest.kt) | 1 | F02, G02 | — |
| [MediaInfoTest](../../app/src/test/java/dev/trainchat/proto/MediaInfoTest.kt) | 4 | E02, E05 | — |
| [MessageCodecFuzzTest](../../app/src/test/java/dev/trainchat/proto/MessageCodecFuzzTest.kt) | 1 | D02, D10 | — |
| [MessageCodecTest](../../app/src/test/java/dev/trainchat/proto/MessageCodecTest.kt) | 11 | D02, D10 | — |
| [MessageSessionTest](../../app/src/test/java/dev/trainchat/proto/MessageSessionTest.kt) | 24 | B08, D02, D05 | — |
| [ChatSyncServiceTest](../../app/src/test/java/dev/trainchat/service/ChatSyncServiceTest.kt) | 3 | F02, G02 | — |
| [SyncEngineTest](../../app/src/test/java/dev/trainchat/sync/SyncEngineTest.kt) | 20 | E06–E09 | — |
| [SyncMathTest](../../app/src/test/java/dev/trainchat/sync/SyncMathTest.kt) | 7 | E06–E09 | — |
| [TestDispatchers](../../app/src/test/java/dev/trainchat/test/TestDispatchers.kt) | фикстура | B01, B04 | — |
| [BackoffPolicyTest](../../app/src/test/java/dev/trainchat/transport/BackoffPolicyTest.kt) | 3 | D05, D06 | — |
| [FakeLink](../../app/src/test/java/dev/trainchat/transport/FakeLink.kt) | фикстура | B08, D02, D05 | — |
| [FakeLinkTest](../../app/src/test/java/dev/trainchat/transport/FakeLinkTest.kt) | 3 | B08, D02, D05 | — |
| [FrameCodecTest](../../app/src/test/java/dev/trainchat/transport/FrameCodecTest.kt) | 7 | D02, D10 | — |
| [LocaleResourcesTest](../../app/src/test/java/dev/trainchat/ui/LocaleResourcesTest.kt) | 1 | F05, F06 | — |
| [SessionEndDeciderTest](../../app/src/test/java/dev/trainchat/ui/SessionEndDeciderTest.kt) | 6 | B02, B05, B06 | — |
| [UiSmokeTest](../../app/src/test/java/dev/trainchat/ui/UiSmokeTest.kt) | 14 | B02, B05, B06 | — |
| [PlaybackSyncPolicyTest](../../app/src/test/java/dev/trainchat/ui/player/PlaybackSyncPolicyTest.kt) | 4 | E04, E05, E09 | — |
| [ChatAutoscrollPolicyTest](../../app/src/test/java/dev/trainchat/ui/screens/ChatAutoscrollPolicyTest.kt) | 3 | D07, D09 | — |
| [RecentRoomsTest](../../app/src/test/java/dev/trainchat/ui/screens/RecentRoomsTest.kt) | 4 | B02, B05, B06 | — |
| [AccessibilityContrastTest](../../app/src/test/java/dev/trainchat/ui/theme/AccessibilityContrastTest.kt) | 2 | B06, F07 | — |
| [FormattersTest](../../app/src/test/java/dev/trainchat/ui/util/FormattersTest.kt) | 15 | F05, F06 | — |
| [GithubReleaseCheckerTest](../../app/src/test/java/dev/trainchat/update/GithubReleaseCheckerTest.kt) | 5 | F08 | — |

Вне app/src остаются `baselineprofile/` (A07, I04) и `tools/playback_probe/` (E06–E10). Их результаты проверяются отдельно от JUnit.
