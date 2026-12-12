package io.github.fermin214.moerise.presentation

import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.fermin214.moerise.data.LanPairingLink
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.BarcodeFormat
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun PairingScanner(
    strings: Strings, onClose: () -> Unit, onPaste: () -> Unit, onUnavailable: () -> Unit, onScan: (String) -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scan by rememberUpdatedState(onScan)
    val unavailable by rememberUpdatedState(onUnavailable)
    val view = remember(context) { PreviewView(context).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }
    DisposableEffect(view, owner) {
        val main = ContextCompat.getMainExecutor(context)
        val background = Executors.newSingleThreadExecutor()
        val provider = ProcessCameraProvider.getInstance(context)
        val preview = Preview.Builder().build().also { it.surfaceProvider = view.surfaceProvider }
        val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
        val reader = MultiFormatReader().apply { setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))) }
        val finished = AtomicBoolean()
        var active = true
        var camera: ProcessCameraProvider? = null
        analysis.setAnalyzer(background) { image ->
            try {
                if (!finished.get()) {
                    val result = readPairingCode(reader, image)
                    if (result != null && finished.compareAndSet(false, true)) main.execute { if (active) scan(result) }
                }
            } finally { image.close() }
        }
        provider.addListener({
            if (active) {
                try {
                    camera = provider.get()
                    camera?.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                } catch (_: Exception) { unavailable() }
            }
        }, main)
        onDispose {
            active = false
            analysis.clearAnalyzer()
            camera?.unbind(preview, analysis)
            background.shutdown()
        }
    }
    PaperPrompt(strings.text("扫描电脑上的二维码", "Scan the code on your computer"), onClose, scrollBody = false,
        body = { AndroidView({ view }, Modifier.fillMaxWidth().aspectRatio(1f).heightIn(max = 280.dp).testTag("pairing_camera")) },
        actions = {
            PaperPromptAction(strings.text("粘贴配对链接", "Paste pairing link"), onPaste)
            PaperPromptAction(strings.text("取消", "Cancel"), onClose)
        })
}

private fun readPairingCode(reader: MultiFormatReader, image: ImageProxy): String? {
    val plane = image.planes[0]
    val buffer = plane.buffer
    val width = image.width
    val height = image.height
    val data = ByteArray(width * height)
    for (row in 0 until height) {
        buffer.position(row * plane.rowStride)
        buffer.get(data, row * width, width)
    }
    val source = PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false)
    return try {
        reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text.takeIf { it.startsWith("moerise-pair://") }
    } catch (_: ReaderException) { null }
    finally { reader.reset() }
}

@Composable
internal fun PastePairingLink(strings: Strings, cameraUnavailable: Boolean, onClose: () -> Unit, onConnect: (String) -> Unit) {
    var value by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    fun submit() {
        invalid = runCatching { LanPairingLink.parse(value) }.isFailure
        if (!invalid) onConnect(value)
    }
    PaperPrompt(strings.text("粘贴配对链接", "Paste pairing link"), onClose, body = {
        if (cameraUnavailable) Text(strings.text("相机不可用，请在电脑上复制配对链接。", "Camera unavailable. Copy the pairing link from your computer."), color = MoeriseColors.Muted)
        PaperTextField(value, { value = it; invalid = false }, strings.text("配对链接", "Pairing link"),
            "pairing_link", true, onSubmit = ::submit)
        if (invalid) Text(connectionError("INVALID_PAIRING_LINK", strings), color = MoeriseColors.Danger)
    }, actions = {
        PaperPromptAction(strings.text("取消", "Cancel"), onClose)
        PaperPromptAction(strings.text("连接", "Connect"), ::submit, enabled = value.isNotBlank(), primary = true)
    })
}
