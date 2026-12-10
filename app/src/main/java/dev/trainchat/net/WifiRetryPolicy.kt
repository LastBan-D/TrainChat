package dev.trainchat.net

/**
 * Политика автоматических повторов подключения к Wi-Fi комнаты.
 *
 * `NETWORK_UNAVAILABLE` приходит и когда сеть ещё не видна, и когда
 * пользователь нажал «Отмена» в системном окне «Подключиться к сети?».
 * Отличить эти случаи API не даёт, поэтому после нескольких подряд идущих
 * отказов прекращаем автоповтор: иначе системный диалог всплывает
 * бесконечно, а экран остаётся в «Восстанавливаем связь».
 *
 * Отказ показывается обычной карточкой ошибки с кнопкой «Повторить» —
 * повтор по нажатию пользователя остаётся возможным.
 */
object WifiRetryPolicy {

    /** Сколько подряд отказов «сеть недоступна» терпим до остановки. */
    const val MAX_CONSECUTIVE_UNAVAILABLE = 2

    fun shouldGiveUp(kind: WifiErrorKind, consecutiveFailures: Int): Boolean =
        kind == WifiErrorKind.NETWORK_UNAVAILABLE &&
            consecutiveFailures >= MAX_CONSECUTIVE_UNAVAILABLE
}
