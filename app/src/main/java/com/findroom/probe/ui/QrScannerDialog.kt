package com.findroom.probe.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight Camera2 + ZXing QR scanner dialog (zero Play Services / MLKit dependency).
 * Scans find-room invite QR codes directly from iPhone Safari screen.
 */
class QrScannerDialog(
    context: Context,
    private val onScanned: (String) -> Unit,
    private val onError: (String) -> Unit,
) : Dialog(context) {

    private val reader = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
    }
    private val found = AtomicBoolean(false)
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private lateinit var textureView: TextureView

    init {
        val root = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(0xFF000000.toInt())
        }
        textureView = TextureView(context).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        root.addView(textureView)

        val hint = TextView(context).apply {
            text = "對準 iPhone 網頁上的房間 QR code"
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xAA000000.toInt())
            setPadding(24, 18, 24, 18)
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            )
        }
        root.addView(hint)

        val cancel = MaterialButton(context).apply {
            text = "取消"
            isAllCaps = false
            setTextColor(0xFFECF5F0.toInt())
            backgroundTintList = ColorStateList.valueOf(0xCC18241E.toInt())
            strokeColor = ColorStateList.valueOf(0xFF324A3C.toInt())
            strokeWidth = 2
            cornerRadius = 48
            setOnClickListener { dismiss() }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = 64 }
        }
        root.addView(cancel)

        setContentView(root)
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = openCamera(st)
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
        setOnDismissListener { closeCamera() }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(st: SurfaceTexture) {
        val thread = HandlerThread("QrCam").also { it.start() }
        bgThread = thread
        val handler = Handler(thread.looper)
        bgHandler = handler

        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val backId = cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: cm.cameraIdList.firstOrNull()

        if (backId == null) {
            onError("找不到後鏡頭")
            dismiss()
            return
        }

        val ir = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2)
        imageReader = ir
        var frameCount = 0
        ir.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (found.get() || (frameCount++ % 3 != 0)) return@setOnImageAvailableListener
                val plane = img.planes[0]
                val buf = plane.buffer
                val yBytes = ByteArray(buf.remaining())
                buf.get(yBytes)
                val source = PlanarYUVLuminanceSource(
                    yBytes,
                    plane.rowStride,
                    img.height,
                    0,
                    0,
                    img.width,
                    img.height,
                    false,
                )
                val bitmap = BinaryBitmap(HybridBinarizer(source))
                val res = runCatching { reader.decodeWithState(bitmap) }.getOrNull()
                if (res != null && found.compareAndSet(false, true)) {
                    textureView.post {
                        onScanned(res.text)
                        dismiss()
                    }
                }
            } finally {
                img.close()
                reader.reset()
            }
        }, handler)

        try {
            cm.openCamera(backId, object : CameraDevice.StateCallback() {
                override fun onOpened(dev: CameraDevice) {
                    camera = dev
                    st.setDefaultBufferSize(640, 480)
                    val previewSurface = Surface(st)
                    val surfaces = listOf(previewSurface, ir.surface)
                    @Suppress("DEPRECATION")
                    dev.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(previewSurface)
                                addTarget(ir.surface)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            }
                            runCatching { s.setRepeatingRequest(req.build(), null, handler) }
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            textureView.post {
                                onError("相機預覽設定失敗")
                                dismiss()
                            }
                        }
                    }, handler)
                }

                override fun onDisconnected(dev: CameraDevice) {
                    dev.close()
                }

                override fun onError(dev: CameraDevice, error: Int) {
                    dev.close()
                    textureView.post {
                        onError("開啟相機錯誤 ($error)")
                        dismiss()
                    }
                }
            }, handler)
        } catch (e: Exception) {
            onError("無法開啟相機：${e.message}")
            dismiss()
        }
    }

    private fun closeCamera() {
        runCatching { session?.close() }
        session = null
        runCatching { camera?.close() }
        camera = null
        runCatching { imageReader?.close() }
        imageReader = null
        bgThread?.quitSafely()
        bgThread = null
        bgHandler = null
    }
}
