@file:Suppress("FunctionNaming")

package dev.trainchat.ui.join

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.trainchat.R
import dev.trainchat.di.UiBlePermissions

/** Состояние запросов Bluetooth LE и камеры на экране входа. */
@Immutable
internal data class JoinPermissionState(
    val bleGranted: Boolean,
    val permissionResolved: Boolean,
    val cameraGranted: Boolean,
    val cameraDenied: Boolean,
    val requestBle: () -> Unit,
    val requestCamera: () -> Unit,
    val openAppSettings: () -> Unit,
)

/**
 * Запрашивает Bluetooth LE при входе на экран, камеру — после Bluetooth LE. Повторный
 * запрос сбрасывает «проверку разрешений», чтобы карточка отказа исчезла.
 */
@Composable
internal fun rememberJoinPermissionState(
    onCameraDenied: () -> Unit,
    onBleGranted: () -> Unit,
): JoinPermissionState {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val bleGrantedInitially = UiBlePermissions.allGranted(context)
    var bleGranted by remember { mutableStateOf(bleGrantedInitially) }
    var permissionResolved by remember { mutableStateOf(bleGrantedInitially) }
    var cameraGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var cameraDenied by remember { mutableStateOf(false) }
    val currentCameraDenied by rememberUpdatedState(onCameraDenied)
    val currentBleGranted by rememberUpdatedState(onBleGranted)

    androidx.compose.runtime.DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val nearby = UiBlePermissions.allGranted(context)
                bleGranted = nearby
                permissionResolved = true
                cameraGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
                cameraDenied = !cameraGranted
                if (nearby) currentBleGranted()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        cameraGranted = granted
        cameraDenied = !granted
        if (!granted) currentCameraDenied()
    }

    fun requestCameraIfNeeded() {
        if (!cameraGranted) cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
    }

    val blePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val granted = grants.isNotEmpty() &&
            grants.values.all { it } &&
            UiBlePermissions.allGranted(context)
        bleGranted = granted
        permissionResolved = true
        if (granted) {
            currentBleGranted()
            requestCameraIfNeeded()
        }
    }

    LaunchedEffect(Unit) {
        if (!bleGranted) {
            blePermissionLauncher.launch(UiBlePermissions.required())
        } else {
            requestCameraIfNeeded()
        }
    }

    return JoinPermissionState(
        bleGranted = bleGranted,
        permissionResolved = permissionResolved,
        cameraGranted = cameraGranted,
        cameraDenied = cameraDenied,
        requestBle = {
            permissionResolved = false
            blePermissionLauncher.launch(UiBlePermissions.required())
        },
        requestCamera = ::requestCameraIfNeeded,
        openAppSettings = { openAppSettings(context) },
    )
}

private fun openAppSettings(context: Context) {
    try {
        context.startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                "package:${context.packageName}".toUri(),
            ),
        )
    } catch (_: Exception) {
        // настройки приложения недоступны на этой прошивке
    }
}

/** Карточка отказа в разрешениях Bluetooth LE с повторным запросом и настройками. */
@Composable
internal fun JoinPermissionDeniedCard(
    onAllow: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.join_wifi_permission_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.join_wifi_permission_body),
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(
                onClick = onAllow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.common_allow))
            }
            OutlinedButton(
                onClick = onOpenSettings,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.common_open_settings))
            }
        }
    }
}

@Composable
internal fun JoinCameraDeniedCard(
    onAllow: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.join_camera_permission_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.join_camera_permission_body), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onAllow, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.common_allow))
            }
            OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.common_open_settings))
            }
        }
    }
}

/** Проверка разрешений ещё идёт — действий пока нет. */
@Composable
internal fun JoinCheckingPermissions() {
    Text(
        text = stringResource(R.string.join_checking_permissions),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}
