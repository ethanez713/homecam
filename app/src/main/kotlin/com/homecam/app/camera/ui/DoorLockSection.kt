package com.homecam.app.camera.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.homecam.app.R
import com.homecam.app.ui.kit.Badge
import com.homecam.app.ui.kit.Eyebrow
import com.homecam.app.ui.kit.ListRow
import com.homecam.app.ui.kit.LucideIcon
import com.homecam.app.ui.kit.PaperCard
import com.homecam.app.ui.kit.SecondaryButton
import com.homecam.app.ui.kit.Tone
import com.homecam.app.unlock.DoorLockProvider

enum class DoorLockConnection { Absent, Ready, Connected, Denied, Failed }

@Composable
fun DoorLockSection(preview: DoorLockConnection? = null) {
    val context = LocalContext.current
    val factory = remember { DoorLockProvider.factory() }
    var link by remember {
        mutableStateOf(
            when {
                factory == null -> DoorLockConnection.Absent
                DoorLockProvider.isConnected -> DoorLockConnection.Connected
                else -> DoorLockConnection.Ready
            },
        )
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val needed = factory?.permissions.orEmpty()
        if (needed.any { result[it] != true }) {
            link = DoorLockConnection.Denied
            return@rememberLauncherForActivityResult
        }
        link = if (DoorLockProvider.connect(context)) DoorLockConnection.Connected else DoorLockConnection.Failed
    }
    val shown = preview ?: link
    val onConnect: () -> Unit = {
        if (preview == null) {
            try {
                ask.launch(factory?.permissions.orEmpty().toTypedArray())
            } catch (_: Throwable) {
                link = DoorLockConnection.Failed
            }
        }
    }

    Column(Modifier.fillMaxWidth()) {
        Eyebrow("Door lock")
        when (shown) {
            DoorLockConnection.Absent -> PaperCard(padding = 0.dp) {
                ListRow("No door lock driver", leading = { LucideIcon(R.drawable.lucide_lock, null) })
            }
            DoorLockConnection.Ready -> ConnectDoorLock(onConnect)
            DoorLockConnection.Connected -> PaperCard(padding = 0.dp) {
                ListRow("Door lock", leading = { LucideIcon(R.drawable.lucide_lock, null) }) {
                    Badge("Connected", Tone.SUCCESS, dot = true)
                }
            }
            DoorLockConnection.Denied -> {
                PaperCard(padding = 0.dp) {
                    ListRow("Permission denied", leading = { LucideIcon(R.drawable.lucide_lock, null) }) {
                        Badge("Denied", Tone.DANGER, dot = true)
                    }
                }
                Spacer(Modifier.height(8.dp))
                ConnectDoorLock(onConnect)
            }
            DoorLockConnection.Failed -> {
                PaperCard(padding = 0.dp) {
                    ListRow("Couldn't connect", leading = { LucideIcon(R.drawable.lucide_lock, null) }) {
                        Badge("Failed", Tone.WARNING, dot = true)
                    }
                }
                Spacer(Modifier.height(8.dp))
                ConnectDoorLock(onConnect)
            }
        }
    }
}

@Composable
private fun ConnectDoorLock(onConnect: () -> Unit) {
    SecondaryButton("Connect door lock", onConnect, Modifier.fillMaxWidth(), icon = R.drawable.lucide_lock)
}
