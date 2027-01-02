package dev.trainchat.chat

import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.Typing
import dev.trainchat.test.installMainDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatReactionAndHistoryTest {
    @Test
    fun `repeated reaction from the same sender counts once`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(id = "peer-2", text = "привет", sentAtMillis = 1L, senderId = "peer"),
        )
        val reaction = dev.trainchat.proto.Reaction(
            messageId = "peer-2",
            emoji = "👍",
            senderId = "peer",
            senderName = "Гость",
        )
        transport.deliver(reaction)
        transport.deliver(reaction)
        runCurrent()

        assertEquals(1, repository.messages.value.single().reactions["👍"])
    }

    @Test
    fun `repeated local reaction counts once`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1_000L },
            newId = { "mine-1" },
        )
        repository.start()
        runCurrent()

        val sent = checkNotNull(repository.send("привет"))
        assertTrue(repository.react(sent.id, "👍"))
        repository.react(sent.id, "👍")
        runCurrent()

        assertEquals(1, repository.messages.value.single().reactions["👍"])
    }

    @Test
    fun `reaction keys are bounded with oldest evicted`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope, maxTrackedIds = 4)
        repository.start()
        runCurrent()

        repeat(6) { index ->
            transport.deliver(
                ChatMessageWire(id = "m$index", text = "t$index", sentAtMillis = index.toLong()),
            )
        }
        runCurrent()
        // Флуд уникальных ключей не растит память сверх лимита.
        repeat(6) { index ->
            transport.deliver(
                dev.trainchat.proto.Reaction(
                    messageId = "m$index",
                    emoji = "👍",
                    senderId = "peer-$index",
                ),
            )
        }
        runCurrent()
        assertEquals("ключи реакций ограничены лимитом", 4, repository.trackedReactionCount())

        // Повтор той же реакции для текущего сообщения по-прежнему игнорируется.
        transport.deliver(
            dev.trainchat.proto.Reaction(messageId = "m5", emoji = "👍", senderId = "peer-5"),
        )
        runCurrent()
        assertEquals(
            "повтор реакции не накручивает счётчик",
            1,
            repository.messages.value.first { it.id == "m5" }.reactions["👍"],
        )

        // Ключ вытеснен из in-memory кэша, но сохранён в самой записи:
        // повторная доставка по-прежнему не накручивает счётчик.
        transport.deliver(
            dev.trainchat.proto.Reaction(messageId = "m0", emoji = "👍", senderId = "peer-0"),
        )
        runCurrent()
        assertEquals(
            "вытеснение кэша не приводит к повторному счёту",
            1,
            repository.messages.value.first { it.id == "m0" }.reactions["👍"],
        )
    }

    @Test
    fun `reaction with too long message id is ignored`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(id = "m1", text = "t", sentAtMillis = 1L, senderId = "peer"),
        )
        transport.deliver(
            dev.trainchat.proto.Reaction(
                messageId = "x".repeat(200),
                emoji = "👍",
                senderId = "peer",
            ),
        )
        runCurrent()

        assertEquals("длинный id не должен занимать бюджет", 0, repository.trackedReactionCount())
        assertTrue(repository.messages.value.single().reactions.isEmpty())
    }

    @Test
    fun `reaction with too long sender id is ignored`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(id = "m1", text = "t", sentAtMillis = 1L, senderId = "peer"),
        )
        transport.deliver(
            dev.trainchat.proto.Reaction(
                messageId = "m1",
                emoji = "👍",
                senderId = "p".repeat(200),
            ),
        )
        runCurrent()

        assertEquals(0, repository.trackedReactionCount())
        assertTrue(repository.messages.value.single().reactions.isEmpty())
    }

    @Test
    fun `unknown reaction id does not consume dedup budget`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        repeat(5) { index ->
            transport.deliver(
                dev.trainchat.proto.Reaction(
                    messageId = "ghost-$index",
                    emoji = "👍",
                    senderId = "peer",
                ),
            )
        }
        runCurrent()

        assertEquals(
            "реакция на неизвестный id не должна занимать слот",
            0,
            repository.trackedReactionCount(),
        )
    }

    @Test
    fun `clear resets reaction dedup`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope, maxTrackedIds = 4)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(id = "m1", text = "t", sentAtMillis = 1L, senderId = "peer"),
        )
        transport.deliver(
            dev.trainchat.proto.Reaction(messageId = "m1", emoji = "👍", senderId = "peer"),
        )
        runCurrent()
        assertEquals(1, repository.trackedReactionCount())

        repository.clear()
        runCurrent()

        assertEquals("очистка истории сбрасывает и реакции", 0, repository.trackedReactionCount())
    }

    @Test
    fun `legacy message without author cannot be edited or deleted from the network`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        // Сообщение из старой истории без senderId: автора проверить нельзя.
        transport.deliver(ChatMessageWire(id = "legacy", text = "старое", sentAtMillis = 1L))
        transport.deliver(ChatEdit(id = "legacy", text = "подделка", senderId = "чужой"))
        transport.deliver(ChatDelete(id = "legacy", senderId = "чужой"))
        runCurrent()

        val message = repository.messages.value.single()
        assertEquals("текст не подделан", "старое", message.text)
    }

    @Test
    fun `react ignores unknown id and overlong emoji`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        repository.react("нет-такого", "👍")
        repository.react("m1", "abcdefghijk")
        runCurrent()

        assertTrue(
            "ничего не должно уйти в сеть",
            transport.sent.none { it is dev.trainchat.proto.Reaction },
        )
    }

    @Test
    fun `image is split into frames of the size limit`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport,
            backgroundScope,
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )
        repository.start()
        runCurrent()

        val base64 = "A".repeat(100_000)
        repository.sendImage(base64, caption = "подпись")

        val wire = transport.sent.filterIsInstance<ChatMessageWire>().single()
        assertEquals("100000 / 8000 rounds up to 13 frames", 13, wire.imageChunks)

        val chunks = transport.sent.filterIsInstance<ChatImageChunk>()
        assertEquals(13, chunks.size)
        assertTrue(
            "кадр не больше лимита",
            chunks.all { it.data.toByteArray().size <= ChatRepository.IMAGE_SEND_CHUNK_BYTES },
        )
        assertEquals("фото собирается обратно без потерь", base64, chunks.joinToString("") { it.data })
    }

    @Test
    fun `non-ascii image payload is split by bytes not chars`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport,
            backgroundScope,
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )
        repository.start()
        runCurrent()

        // «Ф» — 2 байта в UTF-8: посимвольная нарезка дала бы кадр вдвое
        // больше лимита, и кадр не поместился бы в 65535 байт.
        val payload = "Ф".repeat(30_000)
        repository.sendImage(payload)

        val chunks = transport.sent.filterIsInstance<ChatImageChunk>()
        assertEquals("60_000 UTF-8 bytes / 8_000 rounds up to 8 frames", 8, chunks.size)
        assertTrue(
            "кадр не больше лимита в байтах",
            chunks.all { it.data.toByteArray().size <= ChatRepository.IMAGE_SEND_CHUNK_BYTES },
        )
        assertEquals(payload, chunks.joinToString("") { it.data })
    }

    @Test
    fun `image chunk from another sender is ignored`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport,
            backgroundScope,
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "photo-1",
                text = "",
                sentAtMillis = 1L,
                senderId = "author",
                senderKey = "key-author",
                imageChunks = 1,
            ),
        )
        transport.deliver(
            ChatImageChunk(
                messageId = "photo-1",
                index = 0,
                total = 1,
                data = "AAAA",
                senderId = "other",
                senderKey = "key-other",
            ),
        )
        transport.deliver(
            ChatImageChunk(
                messageId = "photo-1",
                index = 0,
                total = 1,
                data = "AAAA",
                senderId = "author",
                senderKey = "key-other",
            ),
        )
        runCurrent()
        assertEquals(null, repository.messages.value.single().imageBase64)

        transport.deliver(
            ChatImageChunk(
                messageId = "photo-1",
                index = 0,
                total = 1,
                data = "BBBB",
                senderId = "author",
                senderKey = "key-author",
            ),
        )
        runCurrent()
        assertEquals("BBBB", repository.messages.value.single().imageBase64)
    }

    @Test
    fun `lost image chunk leaves message without photo`() = runTest {
        val senderTransport = FakeTransport()
        val receiverTransport = FakeTransport()
        val sender = ChatRepository(
            transport = senderTransport,
            scope = backgroundScope,
            clock = { 1L },
            newId = { "img-2" },
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )
        val receiver = ChatRepository(
            receiverTransport,
            backgroundScope,
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )

        sender.start()
        receiver.start()
        runCurrent()

        sender.sendImage("A".repeat(90_000))
        runCurrent()

        // Теряем последнюю часть фото.
        val chunks = senderTransport.sent.filterIsInstance<dev.trainchat.proto.ChatImageChunk>()
        chunks.dropLast(1).forEach { receiverTransport.deliver(it) }
        senderTransport.sent.filterIsInstance<ChatMessageWire>().forEach { receiverTransport.deliver(it) }
        runCurrent()

        val message = receiver.messages.value.single()
        assertEquals(null, message.imageBase64)
    }

    @Test
    fun `typing is throttled`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope, clock = { 1_000L })
        repository.start()
        runCurrent()

        repository.notifyTyping()
        repository.notifyTyping()
        repository.notifyTyping()
        runCurrent()

        val typingEvents = transport.sent.filterIsInstance<Typing>().filter { it.active }
        assertEquals(1, typingEvents.size)
    }

    @Test
    fun `excess photo headers do not create orphan unread records`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        repeat(ChatRepository.MAX_PENDING_IMAGES + 2) { index ->
            transport.deliver(
                ChatMessageWire(
                    id = "photo-$index",
                    text = "",
                    sentAtMillis = 1L,
                    imageChunks = 1,
                    senderId = "author",
                    senderKey = "key-author",
                ),
            )
            runCurrent()
        }
        assertEquals(ChatRepository.MAX_PENDING_IMAGES, repository.unread.value)
        assertEquals(ChatRepository.MAX_PENDING_IMAGES, repository.messages.value.size)
        advanceTimeBy(121_000)
        runCurrent()
        assertEquals(0, repository.unread.value)
    }

    @Test
    fun `pending image times out and is dropped`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "p1",
                text = "",
                sentAtMillis = 1L,
                imageChunks = 3,
                senderId = "author",
                senderKey = "key-author",
            ),
        )
        runCurrent()
        assertEquals(1, repository.pendingImageCount())

        advanceTimeBy(121_000)
        runCurrent()

        assertEquals(0, repository.pendingImageCount())
    }

    @Test
    fun `room message history is not automatically trimmed`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        repeat(1_200) { index ->
            transport.deliver(
                ChatMessageWire(id = "m$index", text = "сообщение $index", sentAtMillis = index.toLong()),
            )
        }
        runCurrent()

        assertEquals(1_200, repository.messages.value.size)
        assertEquals("сообщение 0", repository.messages.value.first().text)
        assertEquals("сообщение 1199", repository.messages.value.last().text)
    }

    @Test
    fun `history persistence keeps every message beyond the previous cap`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = RoomMemoryStore()
            val transport = FakeTransport()
            val repository = ChatRepository(
                transport,
                backgroundScope,
                store = store,
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()

            repeat(240) { index ->
                transport.deliver(ChatMessageWire(id = "m$index", text = "сообщение $index", sentAtMillis = index.toLong()))
            }
            runCurrent()
            advanceTimeBy(200)
            runCurrent()

            assertEquals(240, store.rooms["room-a"]?.size)
            assertEquals("m0", store.rooms["room-a"]?.first()?.id)
            assertEquals("m239", store.rooms["room-a"]?.last()?.id)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `seen ids are bounded with oldest evicted`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope, maxTrackedIds = 4)
        repository.start()
        runCurrent()

        repeat(6) { index ->
            transport.deliver(
                ChatMessageWire(id = "m$index", text = "t$index", sentAtMillis = index.toLong()),
            )
        }
        runCurrent()
        // Флуд уникальных id не растит дедуп сверх лимита.
        assertEquals("seen ограничен лимитом", 4, repository.trackedSeenIdCount())

        // Свежий id по-прежнему дедуплицируется: повтор не создаёт сообщение.
        transport.deliver(ChatMessageWire(id = "m5", text = "повтор", sentAtMillis = 6L))
        runCurrent()
        assertEquals(
            "свежий id дедуплицируется",
            1,
            repository.messages.value.count { it.id == "m5" },
        )

        // Самый старый id вытеснен, но сообщение ещё в списке: повтор
        // не должен создать вторую строку с тем же id.
        transport.deliver(ChatMessageWire(id = "m0", text = "повтор", sentAtMillis = 7L))
        runCurrent()
        assertEquals(
            "вытесненный id не создаёт дубликат",
            1,
            repository.messages.value.count { it.id == "m0" },
        )
    }

    @Test
    fun `messages stay in arrival order when peer clock is skewed`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope, clock = { 2_000L })
        repository.start()
        runCurrent()

        transport.deliver(ChatMessageWire(id = "b", text = "второе", sentAtMillis = 2_000L))
        transport.deliver(ChatMessageWire(id = "a", text = "первое", sentAtMillis = 1_000L))
        runCurrent()

        assertEquals(listOf(2_000L, 1_000L), repository.messages.value.map { it.sentAtMillis })
        assertEquals(listOf("b", "a"), repository.messages.value.map { it.id })
    }

    @Test
    fun `incoming messages with equal timestamps keep arrival order`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(ChatMessageWire(id = "z", text = "first", sentAtMillis = 2_000L))
        runCurrent()
        transport.deliver(ChatMessageWire(id = "a", text = "second", sentAtMillis = 2_000L))
        runCurrent()

        assertEquals(listOf("z", "a"), repository.messages.value.map { it.id })
    }

    @Test
    fun `restored history ignores system events in unread badge`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = object : dev.trainchat.chat.MessageStore {
                override fun load(roomId: String): List<ChatMessage> = listOf(
                    ChatMessage(
                        id = "peer-1",
                        text = "привет",
                        sentAtMillis = 1_000L,
                        isMine = false,
                        status = MessageStatus.Delivered,
                        senderId = "peer",
                    ),
                    ChatMessage(
                        id = "sys-1",
                        text = "гость присоединился",
                        sentAtMillis = 2_000L,
                        isMine = false,
                        status = MessageStatus.Delivered,
                        isSystem = true,
                    ),
                )

                override fun save(roomId: String, messages: List<ChatMessage>) = true
                override fun clear() = true
            }
            val repository = ChatRepository(
                transport = FakeTransport(),
                scope = backgroundScope,
                store = store,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-1")
            repository.activateRoom()
            runCurrent()

            // messages и unread пишутся в одном блоке на Main: после runCurrent
            // оба состояния уже согласованы.
            assertEquals("системное событие не считается непрочитанным", 1, repository.unread.value)
            assertEquals(
                listOf("peer-1", "sys-1"),
                repository.messages.value.map { it.id },
            )
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    // Реальное время: блокирующий load — тестовый шов, виртуальные часы
    // не могут приостановить синхронный store.
    @Test
    fun `message sent during history load is merged not lost`() = kotlinx.coroutines.runBlocking {
        kotlinx.coroutines.Dispatchers.setMain(kotlinx.coroutines.Dispatchers.Default)
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        )
        val loadStarted = java.util.concurrent.CountDownLatch(1)
        val releaseLoad = java.util.concurrent.CountDownLatch(1)
        try {
            val store = object : dev.trainchat.chat.MessageStore {
                override fun load(roomId: String): List<ChatMessage> {
                    // Загрузка «висит», пока тест не отправит сообщение:
                    // так гарантированно проверяем именно слияние, а не append.
                    loadStarted.countDown()
                    releaseLoad.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    return listOf(
                        ChatMessage(
                            id = "disk-1",
                            text = "старое",
                            sentAtMillis = 1_000L,
                            isMine = false,
                            status = MessageStatus.Delivered,
                            senderId = "peer",
                        ),
                    )
                }

                override fun save(roomId: String, messages: List<ChatMessage>) = true
                override fun clear() = true
            }
            val repository = ChatRepository(
                transport = FakeTransport(),
                scope = scope,
                store = store,
            )
            repository.start()
            repository.switchRoom("room-1")
            repository.activateRoom()
            assertTrue("загрузка истории должна начаться", loadStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
            repository.send("новое")
            // Отпускаем чтение только после отправки: порядок гарантирован.
            releaseLoad.countDown()

            kotlinx.coroutines.withTimeout(10_000) {
                while (repository.messages.value.map { it.text }.sorted() !=
                    listOf("новое", "старое")
                ) {
                    kotlinx.coroutines.delay(20)
                }
            }
            val merged = repository.messages.value
            assertEquals("дубликатов быть не должно", 2, merged.size)
            assertEquals(
                "история с диска идёт раньше нового сообщения",
                listOf("старое", "новое"),
                merged.map { it.text },
            )
            repository.close()
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `cancelled send is marked failed so it can be retried`() = runTest {
        val transport = FakeTransport()
        transport.cancelNextSend = true
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        val outcome = runCatching { repository.send("быстрый ответ") }

        assertTrue(outcome.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(
            "отменённая отправка не должна висеть в статусе Sending",
            MessageStatus.Failed,
            repository.messages.value.single().status,
        )
    }

    @Test
    fun `close flushes last message without waiting for debounce`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = RoomMemoryStore()
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                persistDebounceMs = 60_000,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-1")
            repository.activateRoom()
            runCurrent()
            repository.send("последнее")
            repository.close()
            runCurrent()

            assertEquals(
                listOf("последнее"),
                store.rooms["room-1"].orEmpty().map { it.text },
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `flushNow persists message before debounce and is idempotent`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = RoomMemoryStore()
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                persistDebounceMs = 60_000,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-1")
            repository.activateRoom()
            repository.send("первое")

            repository.flushNow()
            repository.flushNow()

            assertEquals(
                listOf("первое"),
                store.rooms.getValue("room-1").map { it.text },
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `flush does not write history of a room that was never activated`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = RoomMemoryStore()
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                storageDispatcher = dispatcher,
            )
            repository.start()
            // Только switchRoom, без activateRoom: соединения не было.
            repository.switchRoom("room-1")
            repository.send("не должно сохраниться")

            repository.flushNow()

            assertTrue(
                "файл комнаты, к которой не подключились, трогать нельзя",
                store.rooms.isEmpty(),
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `clear keeps the room writable while connected`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = RoomMemoryStore()
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-1")
            repository.activateRoom()
            repository.send("до очистки")
            repository.flushNow()

            repository.clear()
            repository.send("после очистки")
            repository.flushNow()

            assertEquals(
                "после очистки при живом соединении история должна писаться дальше",
                listOf("после очистки"),
                store.rooms["room-1"].orEmpty().map { it.text },
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    // Реальное время: нарезка ждёт затвор на отдельном потоке, отмена приходит
    // в конкретной точке. Виртуальный планировщик здесь не воспроизводит гонку.
    @Test
    fun `cancelled image send does not leave message stuck in sending`() = runBlocking {
        kotlinx.coroutines.Dispatchers.setMain(kotlinx.coroutines.Dispatchers.Default)
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        )
        // Нарезка ждёт «затвор» на отдельном потоке: отмена приходит ровно на
        // `withContext(imageDispatcher)` — точке, которая раньше была вне try.
        val gate = java.util.concurrent.CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val gated = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                executor.execute {
                    gate.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    block.run()
                }
            }
        }
        try {
            val repository = ChatRepository(
                FakeTransport(),
                scope,
                imageDispatcher = gated,
                imageValidator = { true },
            )
            repository.start()
            val job = launch(kotlinx.coroutines.Dispatchers.Default) {
                repository.sendImage("A".repeat(1_000))
            }
            kotlinx.coroutines.withTimeout(5_000) {
                while (repository.messages.value.isEmpty()) kotlinx.coroutines.delay(10)
            }
            assertEquals(
                MessageStatus.Sending,
                repository.messages.value.single().status,
            )

            job.cancel()
            gate.countDown()
            job.join()

            assertEquals(
                "отмена нарезки не должна оставлять сообщение в Sending",
                MessageStatus.Failed,
                repository.messages.value.single().status,
            )
        } finally {
            gate.countDown()
            executor.shutdownNow()
            scope.coroutineContext.job.cancelAndJoin()
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `clear followed by switchRoom still removes stored history`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            // История уже есть: её загрузка снимает suppressPersist, и
            // последующая запись гарантированно доходит до хранилища.
            val store = RoomMemoryStore().apply {
                rooms["room-1"] = listOf(
                    ChatMessage(
                        id = "old",
                        text = "old",
                        sentAtMillis = 1L,
                        isMine = false,
                        status = MessageStatus.Read,
                    ),
                )
            }
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-1")
            repository.activateRoom()
            runCurrent()
            repository.send("старое")
            repository.flushNow()
            assertTrue(store.rooms["room-1"].orEmpty().any { it.text == "старое" })

            // Очистка идёт через общий планировщик: switchRoom ждёт
            // storeClearJob, поэтому поздняя запись не воскрешает файл.
            repository.clear()
            runCurrent()
            repository.switchRoom("room-2")

            assertTrue(
                "очистка не должна теряться при смене комнаты",
                store.rooms.isEmpty(),
            )
        } finally {
            Dispatchers.resetMain()
        }
    }
}
