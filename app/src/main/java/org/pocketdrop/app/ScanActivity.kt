@file:Suppress("DEPRECATION")

package org.pocketdrop.app

import android.app.Activity
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.Camera
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executors

class ScanActivity : Activity(), TextureView.SurfaceTextureListener {
    private var camera: Camera? = null
    private var ready = false
    private var decoding = false
    private var lastFrame = 0L
    private lateinit var preview: TextureView
    private lateinit var prompt: TextView
    private val decoder = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preview = TextureView(this).apply { surfaceTextureListener = this@ScanActivity }
        val frame = FrameLayout(this).apply { addView(preview) }
        val overlay = object : View(this) {
            val pen = Paint(Paint.ANTI_ALIAS_FLAG)
            val bounds = RectF()
            override fun onDraw(canvas: Canvas) {
                val size = minOf(width * .72f, height * .48f)
                bounds.set((width - size) / 2, (height - size) / 2, (width + size) / 2, (height + size) / 2)
                pen.color = 0x990E1420.toInt()
                canvas.drawRect(0f, 0f, width.toFloat(), bounds.top, pen)
                canvas.drawRect(0f, bounds.bottom, width.toFloat(), height.toFloat(), pen)
                canvas.drawRect(0f, bounds.top, bounds.left, bounds.bottom, pen)
                canvas.drawRect(bounds.right, bounds.top, width.toFloat(), bounds.bottom, pen)
                pen.color = 0xFFA7F2D3.toInt()
                pen.style = Paint.Style.STROKE
                pen.strokeWidth = 4f
                canvas.drawRoundRect(bounds, 15f, 15f, pen)
                pen.style = Paint.Style.FILL
            }
        }
        frame.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 30, 32, 28)
            setBackgroundColor(0xC0121725.toInt())
        }
        header.addView(TextView(this).apply {
            text = "‹   Back"
            textSize = 16f
            setTextColor(0xFFA7F2D3.toInt())
            setPadding(0, 9, 0, 19)
            setOnClickListener { finish() }
        })
        prompt = TextView(this).apply {
            text = "Scan the QR on Ubuntu"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFFF4F6FF.toInt())
        }
        header.addView(prompt)
        frame.addView(header, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        setContentView(frame)
    }

    override fun onResume() {
        super.onResume()
        ready = true
        if (preview.isAvailable) preview.surfaceTexture?.let(::startCamera)
    }

    override fun onPause() {
        ready = false
        stopCamera()
        super.onPause()
    }

    override fun onDestroy() {
        decoder.shutdown()
        super.onDestroy()
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = startCamera(surface)
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        stopCamera()
        return true
    }

    private fun startCamera(texture: SurfaceTexture) {
        if (!ready || camera != null) return
        try {
            val facingBack = (0 until Camera.getNumberOfCameras()).firstOrNull { id ->
                val info = Camera.CameraInfo()
                Camera.getCameraInfo(id, info)
                info.facing == Camera.CameraInfo.CAMERA_FACING_BACK
            } ?: error("No rear camera.")
            val scanner = Camera.open(facingBack)
            camera = scanner
            val parameters = scanner.parameters
            val size = parameters.supportedPreviewSizes
                .filter { it.width >= 640 && it.height >= 480 }
                .minByOrNull { it.width * it.height }
                ?: parameters.previewSize
            parameters.setPreviewSize(size.width, size.height)
            if (Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE in parameters.supportedFocusModes.orEmpty()) {
                parameters.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
            }
            scanner.parameters = parameters
            val info = Camera.CameraInfo()
            Camera.getCameraInfo(facingBack, info)
            scanner.setDisplayOrientation(info.orientation)
            scanner.setPreviewTexture(texture)
            scanner.setPreviewCallback { frame, _ -> scan(frame, size.width, size.height) }
            scanner.startPreview()
        } catch (_: Exception) {
            stopCamera()
            prompt.text = "Camera unavailable. Go back and use Paste pairing code."
        }
    }

    private fun scan(data: ByteArray, width: Int, height: Int) {
        val now = SystemClock.elapsedRealtime()
        if (!ready || decoding || now - lastFrame < 230L) return
        decoding = true
        lastFrame = now
        val snapshot = data.copyOf(width * height)
        decoder.execute {
            val scan = runCatching {
                val source = PlanarYUVLuminanceSource(snapshot, width, height, 0, 0, width, height, false)
                QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
            }.getOrNull()
            runOnUiThread {
                decoding = false
                if (ready && scan != null) {
                    if (runCatching { Pairing.parse(scan) }.isSuccess) {
                        ready = false
                        setResult(RESULT_OK, Intent().putExtra("code", scan))
                        finish()
                    } else {
                        prompt.text = "That isn’t a Pocket Drop code. Try the QR shown on Ubuntu."
                    }
                }
            }
        }
    }

    private fun stopCamera() {
        camera?.let { scanner ->
            runCatching { scanner.setPreviewCallback(null) }
            runCatching { scanner.stopPreview() }
            scanner.release()
        }
        camera = null
    }
}
