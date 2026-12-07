package dev.trainchat.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.trainchat.media.MediaProbe
import dev.trainchat.media.MovieLibrary
import dev.trainchat.data.SettingsStore
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    onBack: () -> Unit,
    onOpenPlayer: () -> Unit,
) {
    val context = LocalContext.current
    val selectedUri by MovieLibrary.uri.collectAsState()
    val selectedName by MovieLibrary.name.collectAsState()
    val selectedInfo by MovieLibrary.info.collectAsState()
    val scope = rememberCoroutineScope()
    var probing by remember { mutableStateOf(false) }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (_: SecurityException) {
                // некоторые файловые менеджеры не дают persistable-доступ
            }
            val name = displayName(context, uri)
            MovieLibrary.select(uri = uri, name = name)
            SettingsStore.movieUri = uri.toString()
            SettingsStore.movieName = name
            scope.launch {
                probing = true
                val info = MediaProbe.probe(context, uri, name, computeSha256 = true)
                // Пока шла проверка, пользователь мог выбрать другой файл.
                if (MovieLibrary.uri.value == uri) {
                    MovieLibrary.setInfo(info)
                    probing = false
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Библиотека") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Назад") } },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Spacer(Modifier.height(4.dp))

            Button(
                onClick = { picker.launch(arrayOf("video/*")) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Выбрать фильм")
            }

            Text(
                text = "Файл не копируется: приложение получает доступ к нему " +
                    "и играет с вашего диска. На втором телефоне нужен тот же файл.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(4.dp))
            Text(text = "Выбранный фильм", style = MaterialTheme.typography.titleMedium)

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        if (selectedUri != null) onOpenPlayer()
                    },
            ) {
                Row(
                    modifier = Modifier.padding(20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = selectedName ?: "Фильм не выбран",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = when {
                                selectedUri == null -> "Нажмите «Выбрать фильм»"
                                probing -> "Проверяем файл…"
                                selectedInfo != null -> buildString {
                                    append("Нажмите, чтобы открыть плеер")
                                    selectedInfo?.sizeBytes?.let { append(" · ${formatSize(it)}") }
                                    selectedInfo?.durationMs?.let { append(" · ${formatDuration(it)}") }
                                }
                                else -> "Нажмите, чтобы открыть плеер"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Spacer(Modifier.weight(1f))

            Button(
                onClick = onOpenPlayer,
                enabled = selectedUri != null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Открыть плеер")
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

private fun displayName(context: Context, uri: Uri): String {
    val cursor = context.contentResolver.query(
        uri,
        arrayOf(OpenableColumns.DISPLAY_NAME),
        null,
        null,
        null,
    )
    cursor?.use { if (it.moveToFirst()) return it.getString(0) }
    return uri.lastPathSegment ?: "Фильм"
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> "%.1f ГБ".format(bytes / 1_000_000_000.0)
    bytes >= 1_000_000L -> "%.0f МБ".format(bytes / 1_000_000.0)
    else -> "${bytes / 1000} КБ"
}

private fun formatDuration(ms: Long): String {
    val totalSeconds = ms / 1_000
    val hours = totalSeconds / 3_600
    val minutes = (totalSeconds % 3_600) / 60
    return if (hours > 0) "%d:%02d ч".format(hours, minutes) else "$minutes мин"
}
