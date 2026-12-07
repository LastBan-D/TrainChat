package dev.trainchat.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.trainchat.BuildConfig
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.di.AppGraph

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onCreateRoom: () -> Unit,
    onJoinRoom: () -> Unit,
    onLibrary: () -> Unit,
    onChat: () -> Unit,
    onSettings: () -> Unit,
) {
    val status by AppGraph.connection.status.collectAsState()
    val peer by AppGraph.connection.peer.collectAsState()
    val unread by AppGraph.chat.unread.collectAsState()
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "TrainChat",
                        fontWeight = FontWeight.SemiBold,
                    )
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Spacer(Modifier.height(4.dp))
            ConnectionCard(status = status, peerName = peer?.name)
            Spacer(Modifier.height(4.dp))

            ActionCard(
                title = "Создать комнату",
                subtitle = "Покажите QR-код — друг подключится по Wi-Fi",
                onClick = onCreateRoom,
            )
            ActionCard(
                title = "Присоединиться",
                subtitle = "Отсканируйте QR-код, чтобы войти в комнату",
                onClick = onJoinRoom,
            )

            Spacer(Modifier.height(8.dp))

            ActionCard(
                title = if (unread > 0) "Чат · $unread" else "Чат",
                subtitle = if (unread > 0) {
                    "Новые сообщения от собеседника"
                } else {
                    "Переписка во время просмотра"
                },
                onClick = onChat,
            )
            ActionCard(
                title = "Библиотека фильмов",
                subtitle = "Фильм должен быть на обоих телефонах",
                onClick = onLibrary,
            )
            ActionCard(
                title = "Настройки",
                subtitle = "Безопасность, звук, синхронизация",
                onClick = onSettings,
            )

            Spacer(Modifier.height(24.dp))
            Text(
                text = "v${BuildConfig.VERSION_NAME} · личная сборка",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun ConnectionCard(status: ConnectionStatus, peerName: String?) {
    val (title, subtitle, active) = when (status) {
        ConnectionStatus.Idle ->
            Triple("Не подключено", "Создайте комнату или присоединитесь", false)
        ConnectionStatus.StartingHotspot ->
            Triple("Создаём точку доступа…", "Разрешите Nearby Wi-Fi, если система спросит", true)
        ConnectionStatus.Hosting ->
            Triple("Ждём гостя", "Покажите QR-код другу", true)
        ConnectionStatus.WaitingApproval ->
            Triple("Гость просит подключиться", "Откройте «Комната» и подтвердите вход", true)
        ConnectionStatus.Searching ->
            Triple("Ищем телефон…", "Проверьте, что оба в одной Wi-Fi-сети", true)
        ConnectionStatus.Connecting ->
            Triple("Подключаемся…", "Открываем соединение", true)
        ConnectionStatus.Handshaking ->
            Triple("Проверяем ключи…", "Шифруем канал", true)
        ConnectionStatus.Connected ->
            Triple("Подключено: ${peerName ?: "собеседник"}", "Можно смотреть фильм", true)
        ConnectionStatus.Reconnecting ->
            Triple("Переподключение…", "Связь пропала, пытаемся восстановить", true)
        ConnectionStatus.RoomClosed ->
            Triple("Комната закрыта", "Ведущий завершил совместный просмотр", false)
        ConnectionStatus.Failed ->
            Triple("Ошибка подключения", "Откройте «Комната» и повторите", false)
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(
                        if (active) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.outline
                        },
                    ),
            )
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ActionCard(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = "›",
                fontSize = 26.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
