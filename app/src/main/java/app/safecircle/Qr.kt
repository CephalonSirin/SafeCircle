package app.safecircle

import androidx.compose.foundation.shape.CircleShape
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Black on white in both themes: inverted QR codes don't scan reliably. */
fun qrBitmap(text: String, size: Int = 720): ImageBitmap = qrImage(text, size).asImageBitmap()

private fun qrImage(text: String, size: Int): Bitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 2))
    val px = IntArray(size * size) { if (m[it % size, it / size]) 0xFF000000.toInt() else -1 }
    return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
}

/**
 * "Send my code" for pairing at a distance: shares the QR as a picture (WhatsApp, email…). Nothing in it is secret;
 * the 6-digit code compared on a phone call is what proves nobody swapped it on the way.
 */
fun shareQr(context: Context, text: String) {
    val file = File(context.cacheDir, "share/safecircle-code.png").apply { parentFile?.mkdirs() }
    file.outputStream().use { qrImage(text, 720).compress(Bitmap.CompressFormat.PNG, 100, it) }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val send = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, context.getString(R.string.qr_send_code)))
}

/** The shared picture of our code: not needed once the pairing is confirmed (nothing secret in it, just tidy). */
fun dropSharedQr(context: Context) = File(context.cacheDir, "share/safecircle-code.png").delete()

/** Reads a QR code from a picture (a screenshot of the partner's code). Null if there's none. Slow: off the main thread. */
fun decodeQr(context: Context, uri: Uri): String? {
    val bmp = runCatching { decodeSampled(context, uri, 2000) }.getOrNull() ?: return null // a 50 MP photo at full size would fill the memory
    val px = IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
    return try {
        QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bmp.width, bmp.height, px))), mapOf(DecodeHintType.TRY_HARDER to true)).text
    } catch (_: ReaderException) {
        null
    }
}

/** Full-screen in-app scanner. Frames are decoded on the phone by ZXing and never leave the app. */
@Composable
fun QrScanner(onResult: (String) -> Unit, onCancel: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    val latestResult by rememberUpdatedState(onResult)
    val executor = remember { Executors.newSingleThreadExecutor() }
    val closed = remember { AtomicBoolean(false) }
    val provider = remember { arrayOfNulls<ProcessCameraProvider>(1) }
    DisposableEffect(Unit) {
        onDispose {
            closed.set(true)
            provider[0]?.unbindAll()
            executor.shutdown()
        }
    }
    BackHandler(onBack = onCancel)

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                PreviewView(ctx).also { view ->
                    val future = ProcessCameraProvider.getInstance(ctx)
                    future.addListener({
                        if (closed.get()) return@addListener // scanner closed before the camera was ready
                        val p = future.get().also { provider[0] = it }
                        val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
                        val analysis = ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()
                        val done = AtomicBoolean(false)
                        analysis.setAnalyzer(executor) { img ->
                            val text = img.use { decode(it) }
                            if (text != null && done.compareAndSet(false, true)) view.post { if (!closed.get()) latestResult(text) }
                        }
                        p.unbindAll()
                        p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                    }, ContextCompat.getMainExecutor(ctx))
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        Column(
            Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                stringResource(R.string.qr_point_camera), color = Color.White,
                modifier = Modifier.padding(bottom = 16.dp).background(Color.Black.copy(alpha = 0.6f), CircleShape).padding(horizontal = 16.dp, vertical = 8.dp),
            )
            Button(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
        }
    }
}

private fun decode(img: ImageProxy): String? {
    val plane = img.planes[0] // Y (luminance) plane is all a QR reader needs
    val bytes = ByteArray(plane.buffer.remaining()).also { plane.buffer.get(it) }
    val source = PlanarYUVLuminanceSource(bytes, plane.rowStride, img.height, 0, 0, img.width, img.height, false)
    return try {
        QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
    } catch (_: ReaderException) {
        null
    }
}
