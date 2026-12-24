package cyou.planasli.kaman

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.hardware.Camera
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.EnumMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal QR scanner (ZXing core + Camera API). Returns the decoded
 * text in EXTRA_RESULT. Kept dependency-light on purpose.
 */
@Suppress("DEPRECATION")
class ScanActivity : Activity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_RESULT = "scan_result"
    }

    private var camera: Camera? = null
    private var previewing = false
    private val decoding = AtomicBoolean(false)
    private val finished = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor()
    private val reader = MultiFormatReader().apply {
        setHints(
            EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
                put(DecodeHintType.POSSIBLE_FORMATS, listOf(BarcodeFormat.QR_CODE))
                put(DecodeHintType.TRY_HARDER, true)
            }
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val surface = SurfaceView(this)
        surface.holder.addCallback(this)
        root.addView(
            surface,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        root.addView(TextView(this).apply {
            text = "QR لینک کمان را داخل کادر بگیر"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(24, 48, 24, 24)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        })
        setContentView(root)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        try {
            camera = Camera.open().apply {
                setDisplayOrientation(90)
                setPreviewDisplay(holder)
                val params = parameters
                val sizes = params.supportedPreviewSizes
                val best = sizes
                    .filter { it.width in 640..1920 }
                    .maxByOrNull { it.width * it.height }
                    ?: sizes.firstOrNull()
                if (best != null) params.setPreviewSize(best.width, best.height)
                if (params.supportedFocusModes.contains(
                        Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
                    )
                ) {
                    params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
                }
                parameters = params
                setPreviewCallback { data, cam -> onFrame(data, cam) }
                startPreview()
            }
            previewing = true
        } catch (e: Exception) {
            setResult(RESULT_CANCELED)
            finish()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // Preview size is fixed at open; nothing to do on rotation (portrait locked).
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        releaseCamera()
    }

    override fun onPause() {
        super.onPause()
        releaseCamera()
    }

    override fun onDestroy() {
        releaseCamera()
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun releaseCamera() {
        try {
            camera?.setPreviewCallback(null)
            if (previewing) camera?.stopPreview()
        } catch (_: Exception) { }
        previewing = false
        try { camera?.release() } catch (_: Exception) { }
        camera = null
    }

    private fun onFrame(data: ByteArray?, cam: Camera) {
        if (data == null || finished.get()) return
        if (!decoding.compareAndSet(false, true)) return
        val size = try {
            cam.parameters.previewSize
        } catch (_: Exception) {
            decoding.set(false)
            return
        }
        val frame = data.copyOf()
        executor.execute {
            try {
                // Camera frames are landscape; rotate 90° for portrait QR.
                val rotated = rotateYuv90(frame, size.width, size.height)
                val source = PlanarYUVLuminanceSource(
                    rotated, size.height, size.width,
                    0, 0, size.height, size.width, false
                )
                val bitmap = BinaryBitmap(HybridBinarizer(source))
                val result = reader.decodeWithState(bitmap)
                if (result != null && finished.compareAndSet(false, true)) {
                    runOnUiThread {
                        setResult(
                            RESULT_OK,
                            Intent().putExtra(EXTRA_RESULT, result.text)
                        )
                        finish()
                    }
                }
            } catch (_: Exception) {
                // No QR in this frame; keep scanning.
            } finally {
                reader.reset()
                decoding.set(false)
            }
        }
    }

    private fun rotateYuv90(data: ByteArray, width: Int, height: Int): ByteArray {
        val out = ByteArray(width * height)
        var index = 0
        for (x in 0 until width) {
            for (y in height - 1 downTo 0) {
                out[index++] = data[y * width + x]
            }
        }
        return out
    }
}
