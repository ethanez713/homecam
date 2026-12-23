package com.homecam.app.viewer.ui

import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.fillMaxWidth
import com.homecam.app.R
import com.homecam.app.qr.QrCode
import com.homecam.app.ui.kit.EmptyState
import com.homecam.app.ui.kit.Gutter
import com.homecam.app.ui.kit.PrimaryButton
import com.homecam.app.ui.kit.Rule
import com.homecam.app.ui.kit.TopBar
import com.homecam.app.ui.theme.Ethan
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.homecam.core.pairing.CameraPairingSession
import com.homecam.proto.PairingInvite
import java.util.concurrent.Executors

@Composable
fun ScanScreen(onBack: () -> Unit, onScanned: (PairingInvite) -> Unit) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
    }
    LaunchedEffect(Unit) { if (!granted) ask.launch(Manifest.permission.CAMERA) }

    Column(Modifier.fillMaxSize()) {
        TopBar("Add a camera", onBack = onBack)
        if (!granted) {
            EmptyState(
                line = "Scanning needs the camera",
                detail = "It is used only to read the pairing code.",
                icon = R.drawable.lucide_qr_code,
            ) { PrimaryButton("Allow", { ask.launch(Manifest.permission.CAMERA) }) }
            return@Column
        }
        Box(Modifier.weight(1f).fillMaxWidth()) { BarcodeCamera(onScanned) }
        Rule()
        Column(Modifier.fillMaxWidth().padding(Gutter)) {
            Text("Point at the code on the camera phone", style = Ethan.type.title3, color = Ethan.colors.textHeading)
            Text(
                "On the camera, choose Pair a device. The code works once and lasts two minutes.",
                style = Ethan.type.bodySmall,
                color = Ethan.colors.textMuted,
            )
        }
    }
}

@Composable
private fun BarcodeCamera(onScanned: (PairingInvite) -> Unit) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val deliver by rememberUpdatedState(onScanned)
    val scanner = remember { InviteScanner { deliver(it) } }

    DisposableEffect(scanner) { onDispose(scanner::close) }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { context -> PreviewView(context).also { scanner.start(it, lifecycleOwner) } },
    )
}

/** Holds the back camera from [start] until [close] and reports the first pairing code it sees, once. */
private class InviteScanner(private val onScanned: (PairingInvite) -> Unit) {
    private val executor = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var finished = false

    fun start(previewView: PreviewView, lifecycleOwner: LifecycleOwner) {
        val main = ContextCompat.getMainExecutor(previewView.context)
        val opening = ProcessCameraProvider.getInstance(previewView.context)
        opening.addListener({
            if (finished) return@addListener
            val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setResolutionSelector(
                    ResolutionSelector.Builder().setResolutionStrategy(
                        ResolutionStrategy(ANALYSIS_SIZE, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
                    ).build(),
                )
                .build()
            analysis.setAnalyzer(executor) { frame ->
                val invite = frame.use { QrCode.read(it.luma(), it.planes[0].rowStride, it.width, it.height) }
                    ?.let(CameraPairingSession::decodeInvite)
                if (invite != null) main.execute { report(invite) }
            }
            try {
                provider = opening.get().also {
                    it.unbindAll()
                    it.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                }
            } catch (e: Exception) {
                Log.w("ScanScreen", "could not open the back camera", e)
            }
        }, main)
    }

    fun close() {
        finished = true
        provider?.unbindAll()
        executor.shutdown()
    }

    /** The code is spent by its first use, so a second frame showing it must not pair again. */
    private fun report(invite: PairingInvite) {
        if (finished) return
        finished = true
        onScanned(invite)
    }

    private fun ImageProxy.luma(): ByteArray {
        val buffer = planes[0].buffer
        return ByteArray(buffer.remaining()).also(buffer::get)
    }

    private companion object {
        val ANALYSIS_SIZE = Size(1280, 720)
    }
}
