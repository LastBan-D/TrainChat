package dev.trainchat.chat

import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Reaction
import dev.trainchat.test.installMainDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatPersistenceTest {
    @Test
    fun `history of another room is not shown and not acknowledged`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = RoomMemoryStore().apply {
                rooms["room-a"] = listOf(
                    ChatMessage(
                        id = "a-1",
                        text = "из комнаты A",
                        sentAtMillis = 1_000L,
                        isMine = false,
                        status = MessageStatus.Delivered,
                        senderId = "peer-a",
                    ),
                )
            }
            val transport = FakeTransport()
            val repository = ChatRepository(
                transport,
                backgroundScope,
                store = store,
                storageDispatcher = dispatcher,
            )
            repository.start()

            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            assertEquals("история комнаты A загружена", 1, repository.unread.value)

            repository.switchRoom("room-b")
            repository.activateRoom()
            runCurrent()
            assertEquals(
                "история комнаты A не видна в комнате B",
                emptyList<ChatMessage>(),
                repository.messages.value,
            )

            transport.sent.clear()
            repository.markRead()
            runCurrent()

            assertEquals(0, repository.unread.value)
            assertTrue(
                "сообщения комнаты A не подтверждаются в комнате B: ${transport.sent}",
                transport.sent.none { it is ChatAck && it.id == "a-1" },
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `mark read acknowledges only messages received in this session`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = RoomMemoryStore().apply {
                rooms["room"] = listOf(
                    ChatMessage(
                        id = "history",
                        text = "из прошлого раза",
                        sentAtMillis = 1_000L,
                        isMine = false,
                        status = MessageStatus.Delivered,
                        senderId = "peer",
                    ),
                )
            }
            val transport = FakeTransport()
            val repository = ChatRepository(
                transport,
                backgroundScope,
                store = store,
                storageDispatcher = dispatcher,
            )
            repository.start()

            repository.switchRoom("room")
            repository.activateRoom()
            runCurrent()

            // Пришло уже в этой сессии, но с «часами» отправителя в прошлом.
            transport.deliver(
                ChatMessageWire(
                    id = "live",
                    text = "сейчас",
                    sentAtMillis = 1L,
                    senderId = "peer",
                    senderKey = "key-peer",
                ),
            )
            runCurrent()

            repository.markRead()
            runCurrent()

            assertEquals(
                "локально прочитано всё, что видно",
                setOf(MessageStatus.Read),
                repository.messages.value.map { it.status }.toSet(),
            )
            assertTrue(
                "подтверждение полученного в этой сессии ушло",
                transport.sent.any { it is ChatAck && it.id == "live" && it.read },
            )
            assertTrue(
                "загруженная история не подтверждается: ${transport.sent}",
                transport.sent.none { it is ChatAck && it.id == "history" && it.read },
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `foreign photo header cannot hijack pending image`() = runTest {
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
                id = "p1",
                text = "",
                sentAtMillis = 1L,
                imageChunks = 2,
                senderId = "author",
                senderKey = "key-author",
            ),
        )
        // Чужой заголовок с тем же id и один чанк от него.
        transport.deliver(
            ChatMessageWire(
                id = "p1",
                text = "",
                sentAtMillis = 2L,
                imageChunks = 1,
                senderId = "other",
                senderKey = "key-other",
            ),
        )
        transport.deliver(
            ChatImageChunk(
                messageId = "p1",
                index = 0,
                total = 1,
                data = "ZZZZ",
                senderId = "other",
                senderKey = "key-other",
            ),
        )
        runCurrent()
        assertEquals(null, repository.messages.value.single().imageBase64)

        // Настоящий автор всё ещё может собрать своё фото.
        transport.deliver(
            ChatImageChunk(
                messageId = "p1",
                index = 0,
                total = 2,
                data = "AAAA",
                senderId = "author",
                senderKey = "key-author",
            ),
        )
        transport.deliver(
            ChatImageChunk(
                messageId = "p1",
                index = 1,
                total = 2,
                data = "BBBB",
                senderId = "author",
                senderKey = "key-author",
            ),
        )
        runCurrent()
        assertEquals("AAAABBBB", repository.messages.value.single().imageBase64)
    }

    @Test
    fun `same author with another key cannot restart pending image`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport,
            backgroundScope,
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "p2",
                text = "",
                sentAtMillis = 1L,
                imageChunks = 2,
                senderId = "author",
                senderKey = "key-a",
            ),
        )
        transport.deliver(
            ChatMessageWire(
                id = "p2",
                text = "",
                sentAtMillis = 2L,
                imageChunks = 1,
                senderId = "author",
                senderKey = "key-b",
            ),
        )
        transport.deliver(
            ChatImageChunk(
                messageId = "p2",
                index = 0,
                total = 1,
                data = "ZZZZ",
                senderId = "author",
                senderKey = "key-b",
            ),
        )
        runCurrent()

        assertEquals(null, repository.messages.value.single().imageBase64)
    }

    @Test
    fun `ack addressed to another author is ignored and read is not downgraded`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 700L },
            newId = { "mine-1" },
        )
        repository.start()
        runCurrent()
        repository.send("тест")

        transport.deliver(ChatAck(id = "mine-1", read = true, senderId = "peer", to = "other"))
        runCurrent()
        assertEquals(MessageStatus.Sent, repository.messages.value.single().status)

        transport.deliver(ChatAck(id = "mine-1", read = true, senderId = "peer", to = "local"))
        runCurrent()
        assertEquals(MessageStatus.Read, repository.messages.value.single().status)

        transport.deliver(ChatAck(id = "mine-1", read = false, senderId = "peer", to = "local"))
        runCurrent()
        assertEquals(MessageStatus.Read, repository.messages.value.single().status)
    }

    private fun storedMessage(id: String, text: String = id) = ChatMessage(
        id = id,
        text = text,
        sentAtMillis = 1_000L,
        isMine = false,
        status = MessageStatus.Delivered,
        senderId = "peer",
    )

    @Test
    fun `switching rooms does not overwrite previous history`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val store = SingleFileStore().apply {
                roomId = "room-a"
                messages = listOf(storedMessage("a-1"))
            }
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            assertEquals(listOf("a-1"), repository.messages.value.map { it.id })

            repository.switchRoom("foreign-room")
            assertEquals("room-a", store.roomId)
            assertEquals(listOf("a-1"), store.messages.map { it.id })

            repository.switchRoom("room-b")
            repository.activateRoom()
            runCurrent()
            assertEquals(2, store.loadCalls)
            advanceTimeBy(600)
            runCurrent()

            assertEquals("история room-a осталась на диске", "room-a", store.roomId)
            assertEquals(listOf("a-1"), store.messages.map { it.id })
            assertEquals("пустой снапшот не должен был записаться", 0, store.emptySaves)
            repository.close()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `last message before switch is persisted to old room`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = RoomMemoryStore().apply {
                rooms["room-a"] = listOf(storedMessage("a-1"))
            }
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()

            // debounce 3 с заведомо не успел: сообщение уходит сразу.
            repository.send("последнее")
            repository.switchRoom("room-b")

            val saved = store.rooms["room-a"].orEmpty().map { it.id }
            assertTrue("старая история на месте", "a-1" in saved)
            assertTrue(
                "последнее сообщение старой комнаты не потеряно: $saved",
                saved.any { it != "a-1" },
            )
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private class BlockingSaveStore : dev.trainchat.chat.MessageStore {
        val rooms = mutableMapOf<String, List<ChatMessage>>()
        val firstSaveStarted = java.util.concurrent.CountDownLatch(1)
        val releaseFirstSave = java.util.concurrent.CountDownLatch(1)
        private val saves = java.util.concurrent.atomic.AtomicInteger()

        override fun load(roomId: String): List<ChatMessage> = rooms[roomId].orEmpty()

        override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
            if (saves.incrementAndGet() == 1) {
                firstSaveStarted.countDown()
                releaseFirstSave.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
            rooms[roomId] = messages
            return true
        }

        override fun clear(): Boolean {
            rooms.clear()
            return true
        }
    }

    // Реальное время: блокирующий save — тестовый шов, чтобы поймать
    // сообщение ровно между снапшотом и записью.
    @Test
    fun `message arriving during save is written to old room too`() = kotlinx.coroutines.runBlocking {
        kotlinx.coroutines.Dispatchers.setMain(kotlinx.coroutines.Dispatchers.Default)
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        )
        try {
            val store = BlockingSaveStore().apply {
                rooms["room-a"] = listOf(storedMessage("a-1"))
            }
            val transport = FakeTransport()
            val repository = ChatRepository(transport, scope, store = store)
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            kotlinx.coroutines.withTimeout(10_000) {
                while (repository.messages.value.none { it.id == "a-1" }) {
                    kotlinx.coroutines.delay(20)
                }
            }

            repository.send("перед сменой")
            val switching = scope.launch(
                kotlinx.coroutines.Dispatchers.Default,
            ) { repository.switchRoom("room-b") }
            assertTrue(
                "первая запись началась",
                store.firstSaveStarted.await(10, java.util.concurrent.TimeUnit.SECONDS),
            )

            // Сообщение приходит, пока снапшот уже пишется.
            transport.deliver(
                ChatMessageWire(id = "during", text = "во время", sentAtMillis = 2L),
            )
            kotlinx.coroutines.withTimeout(10_000) {
                while (repository.messages.value.none { it.id == "during" }) {
                    kotlinx.coroutines.delay(10)
                }
            }
            store.releaseFirstSave.countDown()
            switching.join()

            val saved = store.rooms["room-a"].orEmpty()
            assertTrue(
                "пришедшее во время записи сообщение потеряно: ${saved.map { it.id }}",
                saved.any { it.id == "during" },
            )
            assertTrue(
                "отправленное перед сменой сообщение потеряно: ${saved.map { it.id }}",
                saved.any { it.isMine && it.text == "перед сменой" },
            )
            repository.close()
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `switching room while connected loads its history`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = SingleFileStore().apply {
                roomId = "room-a"
                messages = listOf(storedMessage("a-1"))
            }
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()

            // Второй коллектор appGraph может не прислать Connected повторно:
            // switchRoom обязан сам прочитать историю уже подключённой комнаты.
            repository.switchRoom("room-a")
            runCurrent()

            assertEquals(listOf("a-1"), repository.messages.value.map { it.id })
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `empty history outcome does not block saving`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            // Файла нет: Empty, а не Error. Запись должна остаться разрешённой.
            val store = SingleFileStore()
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            assertEquals(1, store.loadCalls)

            repository.send("новое")
            advanceTimeBy(200)
            runCurrent()

            assertEquals("Empty не должен запрещать запись", "room-a", store.roomId)
            assertEquals(1, store.messages.size)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `deleting all messages persists empty history`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = SingleFileStore()
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            assertEquals(1, store.loadCalls)

            repository.send("последнее")
            advanceTimeBy(ChatRepository.PERSIST_DEBOUNCE_MS + 100)
            runCurrent()
            assertEquals("сообщение должно сохраниться", 1, store.messages.size)

            // Удаляем всё по одному: debounce получит пустой снапшот.
            // Файл принадлежит комнате (Loaded), поэтому пустота —
            // результат удалений, а не очистка состояния при
            // переключении: её надо записать, иначе после рестарта
            // удалённые сообщения «воскреснут».
            val emptyBefore = store.emptySaves
            repository.delete(repository.messages.value.single().id)
            advanceTimeBy(ChatRepository.PERSIST_DEBOUNCE_MS + 100)
            runCurrent()

            assertEquals(
                "удаление последнего сообщения должно записать пустую историю",
                emptyList<ChatMessage>(),
                store.messages,
            )
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `legacy keyless message cannot be edited or deleted by a forged sender`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(ChatMessageWire(id = "legacy", text = "old", sentAtMillis = 1L, senderId = "old-peer"))
        runCurrent()
        // A different signing key cannot claim authorship of a keyless legacy row.
        transport.deliver(ChatEdit(id = "legacy", text = "hacked", senderId = "old-peer", senderKey = "attacker"))
        transport.deliver(ChatDelete(id = "legacy", senderId = "old-peer", senderKey = "attacker"))
        runCurrent()

        assertEquals("old", repository.messages.value.single().text)
    }

    @Test
    fun `manual retry does not forward a message to a replacement peer`() = runTest {
        val transport = FakeTransport()
        var peer = "A|key-a"
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1_000L },
            newId = { "secret-1" },
            currentPeerKey = { peer },
        )
        repository.start()
        runCurrent()
        transport.failNextSend = true
        repository.send("for A")
        assertEquals("A|key-a", repository.messages.value.single().recipientKey)

        peer = "B|key-b"
        assertFalse(repository.retry("secret-1"))
        assertTrue(transport.sent.none { it is ChatMessageWire })

        peer = "A|key-a"
        assertTrue(repository.retry("secret-1"))
        assertTrue(transport.sent.any { it is ChatMessageWire && it.id == "secret-1" })
    }

    @Test
    fun `photo header with both inline and chunked image is rejected`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "both",
                text = "caption",
                sentAtMillis = 1L,
                senderId = "peer",
                senderKey = "peer-key",
                imageBase64 = "QUJD",
                imageChunks = 1,
            ),
        )
        runCurrent()

        assertTrue(repository.messages.value.isEmpty())
        assertEquals(0, repository.pendingImageCount())
    }

    @Test
    fun `reaction keys per message are bounded`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()
        transport.deliver(
            ChatMessageWire(
                id = "m1",
                text = "text",
                sentAtMillis = 1L,
                senderId = "peer",
                senderKey = "peer-key",
            ),
        )
        runCurrent()

        repeat(80) { index ->
            transport.deliver(Reaction(messageId = "m1", emoji = "👍", senderId = "user-$index"))
        }
        runCurrent()

        val message = repository.messages.value.single()
        assertEquals(ChatRepository.MAX_REACTION_KEYS, message.reactionKeys.size)
        assertEquals(ChatRepository.MAX_REACTION_KEYS, message.reactions["👍"])
    }

    @Test
    fun `history read error never overwrites the file`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            var saves = 0
            val store = object : dev.trainchat.chat.MessageStore {
                override fun load(roomId: String): List<ChatMessage> = emptyList()
                override fun loadOutcome(roomId: String) = dev.trainchat.chat.HistoryLoad.Error
                override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
                    saves++
                    return true
                }
                override fun clear() = true
            }
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            repository.send("новое")
            runCurrent()
            assertEquals(HistoryIssue.Read, repository.historyIssue.value)
            advanceTimeBy(600)
            runCurrent()
            assertEquals("битый файл не перезаписывается", 0, saves)
            repository.close()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `read error keeps accepted outgoing and incoming messages after room switch and reopen`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val store = SwitchableRoomStore()
            val original = ChatMessage(
                id = "original-a",
                text = "старое",
                sentAtMillis = 1_000L,
                isMine = false,
                status = MessageStatus.Delivered,
                senderId = "peer",
            )
            store.seed("room-a", listOf(original))
            store.failingRooms += "room-a"
            val transport = FakeTransport()
            var nextId = 0
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 2_000L + nextId },
                newId = { "new-${++nextId}" },
                store = store,
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            assertEquals(HistoryIssue.Read, repository.historyIssue.value)

            val outgoing = checkNotNull(repository.send("новое исходящее"))
            assertEquals(MessageStatus.Sent, outgoing.status)
            assertTrue(transport.sent.any { it is ChatMessageWire && it.text == "новое исходящее" })
            transport.deliver(
                ChatMessageWire(
                    id = "incoming-1",
                    text = "новое входящее",
                    sentAtMillis = 2_500L,
                    senderId = "peer",
                ),
            )
            runCurrent()
            assertTrue(
                "входящее подтверждается только после устойчивой записи",
                transport.sent.any { it is ChatAck && it.id == "incoming-1" },
            )

            repository.switchRoom("room-b")
            runCurrent()
            repository.switchRoom("room-a")
            store.failingRooms -= "room-a"
            repository.activateRoom()
            runCurrent()
            val reopenedIds = repository.messages.value.map { it.id }
            assertEquals(listOf("original-a", "new-1", "incoming-1"), reopenedIds)

            // Свежий экземпляр над тем же хранилищем видит то же состояние.
            val freshTransport = FakeTransport()
            val fresh = ChatRepository(
                transport = freshTransport,
                scope = backgroundScope,
                store = store,
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            fresh.start()
            fresh.switchRoom("room-a")
            fresh.activateRoom()
            runCurrent()
            assertEquals(
                listOf("original-a", "new-1", "incoming-1"),
                fresh.messages.value.map { it.id },
            )
            assertEquals(
                "новое входящее",
                fresh.messages.value.first { it.id == "incoming-1" }.text,
            )
            repository.close()
            fresh.close()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `pending append and read allow receipt snapshots before publication`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val store = SwitchableRoomStore()
            store.failingRooms += "room-a"
            val transport = FakeTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                store = store,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            val observed = mutableListOf<MessageStatus?>()
            store.beforePendingWrite = {
                runBlocking {
                    kotlinx.coroutines.withTimeout(2_000) { repository.resendReadReceipts() }
                }
                observed += repository.messages.value.firstOrNull()?.status
            }
            transport.deliver(ChatMessageWire(id = "incoming", text = "one", sentAtMillis = 1L, senderId = "peer"))
            runCurrent()
            repository.markRead()
            assertEquals(listOf(null, MessageStatus.Delivered), observed)
            assertEquals(MessageStatus.Read, repository.messages.value.single().status)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `cancelled storage releases writer and state locks in order`() = runTest {
        val lock = HistoryStateLock()
        val writing = launch {
            lock.withLock {
                lock.duringStorage { kotlinx.coroutines.awaitCancellation() }
            }
        }
        runCurrent()
        val next = async { lock.withLock { 42 } }
        runCurrent()
        assertFalse(next.isCompleted)
        assertTrue(lock.snapshot { true })
        writing.cancelAndJoin()
        assertEquals(42, next.await())
    }

    @Test
    fun `failed pending write rejects outgoing and incoming and keeps original history`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val store = SwitchableRoomStore()
            val original = ChatMessage(
                id = "original-a",
                text = "старое",
                sentAtMillis = 1_000L,
                isMine = false,
                status = MessageStatus.Delivered,
                senderId = "peer",
            )
            store.seed("room-a", listOf(original))
            store.failingRooms += "room-a"
            store.failPendingWrites = true
            val transport = FakeTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                store = store,
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            assertEquals(HistoryIssue.Read, repository.historyIssue.value)

            assertNull(repository.send("не принято"))
            assertTrue(transport.sent.isEmpty())
            transport.deliver(
                ChatMessageWire(
                    id = "incoming-rejected",
                    text = "входящее не принято",
                    sentAtMillis = 2_000L,
                    senderId = "peer",
                ),
            )
            runCurrent()
            assertTrue("входящее без устойчивой записи не подтверждается", transport.sent.isEmpty())
            assertTrue(repository.messages.value.isEmpty())
            assertEquals(listOf(original), store.rooms["room-a"])
            assertEquals(0, store.baseSaves)

            store.failPendingWrites = false
            assertNotNull(repository.send("принято позже"))
            transport.deliver(
                ChatMessageWire(
                    id = "incoming-retried",
                    text = "входящее принято",
                    sentAtMillis = 2_100L,
                    senderId = "peer",
                ),
            )
            runCurrent()
            assertTrue(transport.sent.any { it is ChatAck && it.id == "incoming-retried" })
            assertEquals(listOf(original), store.rooms["room-a"])
            repository.close()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `pending merge preserves edits reactions and is idempotent across retries`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val store = SwitchableRoomStore()
            store.seed(
                "room-a",
                listOf(
                    ChatMessage(
                        id = "original-a",
                        text = "старое",
                        sentAtMillis = 1_000L,
                        isMine = false,
                        status = MessageStatus.Delivered,
                        senderId = "peer",
                    ),
                ),
            )
            store.failingRooms += "room-a"
            val transport = FakeTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 3_000L },
                newId = { "pending-1" },
                store = store,
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            val sent = checkNotNull(repository.send("черновик"))
            assertTrue(repository.edit(sent.id, "исправлено"))
            assertTrue(repository.react(sent.id, "👍"))
            repository.switchRoom("room-b")
            runCurrent()
            store.failingRooms -= "room-a"
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            val merged = repository.messages.value
            assertEquals(listOf("original-a", "pending-1"), merged.map { it.id })
            assertEquals("исправлено", merged[1].text)
            assertEquals(mapOf("👍" to 1), merged[1].reactions)
            assertEquals(1, store.baseSaves)
            assertTrue(store.pending["room-a"].isNullOrEmpty())

            // Повторное открытие не меняет результат и не дублирует строки.
            repository.switchRoom("room-b")
            runCurrent()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            assertEquals(listOf("original-a", "pending-1"), repository.messages.value.map { it.id })
            assertEquals("исправлено", repository.messages.value[1].text)
            repository.close()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `failedReactionRollbackInPendingModeLeavesNoGhostReaction`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val store = SwitchableRoomStore()
            store.failingRooms += "room-a"
            val transport = FakeTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                store = store,
                isConnected = { true },
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
                currentPeerKey = { "guest|peer-key" },
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertEquals(HistoryIssue.Read, repository.historyIssue.value)

            transport.deliver(
                ChatMessageWire(id = "msg-1", text = "привет", sentAtMillis = 2_000L, senderId = "peer"),
            )
            runCurrent()
            assertTrue(repository.messages.value.single { it.id == "msg-1" }.reactions.isEmpty())

            transport.failNextSend = true
            assertFalse(repository.react("msg-1", "👍"))
            val afterRollback = repository.messages.value.single { it.id == "msg-1" }
            assertTrue(afterRollback.reactions.isEmpty())
            assertTrue(afterRollback.reactionKeys.isEmpty())
            val pendingAfterRollback = store.loadPendingChanges("room-a")
                ?.messages
                ?.singleOrNull { it.id == "msg-1" }
            assertNotNull(pendingAfterRollback)
            assertTrue(pendingAfterRollback!!.reactions.isEmpty())
            assertTrue(pendingAfterRollback.reactionKeys.isEmpty())

            repository.switchRoom("room-b")
            runCurrent()
            store.failingRooms -= "room-a"
            repository.switchRoom("room-a")
            runCurrent()

            val reopened = repository.messages.value.single { it.id == "msg-1" }
            assertTrue(reopened.reactions.isEmpty())
            assertTrue(reopened.reactionKeys.isEmpty())
            assertTrue(store.pending["room-a"].orEmpty().isEmpty())

            transport.failNextSend = false
            assertTrue(repository.react("msg-1", "👍"))
            assertEquals(1, transport.sent.filterIsInstance<Reaction>().size)
            assertEquals(mapOf("👍" to 1), repository.messages.value.single { it.id == "msg-1" }.reactions)
            repository.close()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `delete own message during room switch commits to original snapshot room`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val store = SwitchableRoomStore()
            store.seed(
                "room-a",
                listOf(
                    ChatMessage(
                        id = "mine-1",
                        text = "delete me",
                        sentAtMillis = 1_000L,
                        isMine = true,
                        status = MessageStatus.Sent,
                        senderId = "local",
                        recipientKey = "guest|peer-key",
                    ),
                ),
            )
            val transport = FakeTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                store = store,
                isConnected = { true },
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
                currentPeerKey = { "guest|peer-key" },
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertEquals(listOf("mine-1"), repository.messages.value.map { it.id })

            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            transport.deleteEntered = entered
            transport.deleteGate = gate
            val deleting = async { repository.delete("mine-1") }
            runCurrent()
            assertTrue(entered.isCompleted)

            repository.switchRoom("room-b")
            runCurrent()
            assertEquals("room-b", repository.historyRoom.value)
            gate.complete(Unit)
            runCurrent()

            assertTrue(deleting.await())
            assertTrue(store.rooms["room-a"].orEmpty().none { it.id == "mine-1" })
            assertTrue(repository.messages.value.isEmpty())
            repository.close()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    private class SwitchableRoomStore :
        dev.trainchat.chat.MessageStore,
        dev.trainchat.chat.PendingDeleteStore {
        val rooms = mutableMapOf<String, List<ChatMessage>>()
        val pending = mutableMapOf<String, List<ChatMessage>>()
        val failingRooms = mutableSetOf<String>()
        var beforePendingWrite: () -> Unit = {}
        var failPendingWrites = false
        var baseSaves = 0
        private val pendingDeletes = mutableListOf<dev.trainchat.chat.PendingDeleteIntent>()

        fun seed(room: String, messages: List<ChatMessage>) {
            rooms[room] = messages
        }

        override fun load(roomId: String): List<ChatMessage> = loadOutcome(roomId).let {
            (it as? dev.trainchat.chat.HistoryLoad.Loaded)?.messages.orEmpty()
        }

        override fun loadOutcome(roomId: String): dev.trainchat.chat.HistoryLoad {
            if (roomId in failingRooms) return dev.trainchat.chat.HistoryLoad.Error
            val messages = rooms[roomId].orEmpty()
            return if (messages.isEmpty()) dev.trainchat.chat.HistoryLoad.Empty else dev.trainchat.chat.HistoryLoad.Loaded(messages)
        }

        override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
            if (roomId in failingRooms) return false
            baseSaves++
            rooms[roomId] = messages
            return true
        }

        override fun loadPending(roomId: String): List<ChatMessage>? = pending[roomId].orEmpty()

        override fun savePending(roomId: String, messages: List<ChatMessage>): Boolean {
            beforePendingWrite()
            if (failPendingWrites) return false
            pending[roomId] = messages
            return true
        }

        override fun clearPending(roomId: String): Boolean {
            pending.remove(roomId)
            return true
        }

        override fun clear(): Boolean {
            rooms.clear()
            pending.clear()
            pendingDeletes.clear()
            return true
        }

        override fun rememberPendingDelete(intent: dev.trainchat.chat.PendingDeleteIntent): Boolean {
            if (intent !in pendingDeletes) pendingDeletes += intent
            return true
        }

        override fun pendingDeleteIntents(): List<dev.trainchat.chat.PendingDeleteIntent> = pendingDeletes.toList()

        override fun completePendingDelete(intent: dev.trainchat.chat.PendingDeleteIntent): Boolean = pendingDeletes.remove(intent)
    }

    /** Имитация одного history.enc: файл принадлежит только одной комнате. */
}
