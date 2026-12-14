package dev.trainchat.test

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.setMain

/**
 * Общий планировщик теста: Main и фоновые корутины идут по виртуальному
 * времени `runTest`. Возвращённый диспетчер передаётся в storage/image-точки,
 * чтобы запись истории не уходила на реальный IO.
 *
 * Вызывать внутри [kotlinx.coroutines.test.runTest]; сброс Main — в finally.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.installMainDispatcher(): CoroutineDispatcher {
    val dispatcher = StandardTestDispatcher(testScheduler)
    Dispatchers.setMain(dispatcher)
    return dispatcher
}
