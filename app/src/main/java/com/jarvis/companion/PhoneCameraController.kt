package com.jarvis.companion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 폰 카메라 미리보기 + 자비스가 볼 프레임 수집.
 *
 * 화면에 보이는 그 장면을 1.5초 간격으로 조용히 한 장씩 뽑아 [VisionFrameStore]에 올려 둔다.
 * 자비스는 사용자가 말을 걸 때 그 프레임을 꺼내 같이 본다.
 */
class PhoneCameraController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner
) {

    private val source = PhoneCameraSource()
    private val captureExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private var cameraProvider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var surfaceProvider: Preview.SurfaceProvider? = null
    private var frameLoop: Job? = null

    @Volatile
    private var capturePending = false

    var lensFacing: Int = CameraSelector.LENS_FACING_BACK
        private set

    val isPreviewing: Boolean
        get() = imageCapture != null

    /** 미리보기 화면에 카메라를 붙인다. 실패하면 오류 문구를 onResult로 돌려준다. */
    fun bind(provider: Preview.SurfaceProvider, facing: Int, onResult: (String?) -> Unit) {
        surfaceProvider = provider
        lensFacing = facing
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val cameraProvider = future.get()
                this.cameraProvider = cameraProvider
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(provider) }
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                val selector = CameraSelector.Builder().requireLensFacing(facing).build()
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(lifecycleOwner, selector, preview, capture)
                imageCapture = capture
                VisionFrameStore.setEnabled(true)
                startFrameLoop()
                onResult(null)
            } catch (e: Exception) {
                imageCapture = null
                VisionFrameStore.setEnabled(false)
                onResult(e.message ?: "카메라를 열 수 없습니다")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    /** 같은 미리보기 화면에서 앞/뒤 카메라만 바꾼다. */
    fun switchLens(onResult: (String?) -> Unit) {
        val provider = surfaceProvider ?: return
        val next = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        bind(provider, next, onResult)
    }

    fun unbind() {
        stopFrameLoop()
        try {
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
        }
        imageCapture = null
        VisionFrameStore.setEnabled(false)
    }

    /** 화면이 사라질 때 한 번. 이후에는 다시 bind할 수 없다. */
    fun release() {
        unbind()
        try {
            captureExecutor.shutdown()
        } catch (_: Exception) {
        }
    }

    /** 0.4.8: '필요할 때만' 모드에서 부름을 받은 뒤 이 시각까지는 계속 본다(이어지는 질문을 빠르게). */
    @Volatile
    private var warmUntil = 0L

    private fun startFrameLoop() {
        stopFrameLoop()
        VisionFrameStore.freshRequester = {
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            handler.post {
                warmUntil = System.currentTimeMillis() + WARM_WINDOW_MS
                grabFrame()
            }
        }
        frameLoop = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            while (true) {
                val always = JarvisPrefs.getCameraMode(context) == JarvisPrefs.CAMERA_ALWAYS
                if (always || System.currentTimeMillis() < warmUntil) grabFrame()
                delay(FRAME_INTERVAL_MS)
            }
        }
    }

    private fun stopFrameLoop() {
        VisionFrameStore.freshRequester = null
        frameLoop?.cancel()
        frameLoop = null
        capturePending = false
    }

    private fun grabFrame() {
        val capture = imageCapture ?: return
        if (capturePending) return
        capturePending = true
        try {
            capture.takePicture(captureExecutor, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    try {
                        val frame = image.toVisionFrame()
                        if (frame != null) source.publish(frame.first, frame.second)
                    } catch (_: Exception) {
                    } finally {
                        image.close()
                        capturePending = false
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    capturePending = false
                }
            })
        } catch (_: Exception) {
            capturePending = false
        }
    }

    /** 촬영된 프레임을 자비스에게 보낼 JPEG와 화면 변화 비교용 썸네일로 바꾼다. */
    private fun ImageProxy.toVisionFrame(): Pair<ByteArray, IntArray>? {
        if (format != ImageFormat.JPEG) return null
        val buffer = planes.firstOrNull()?.buffer ?: return null
        val raw = ByteArray(buffer.remaining())
        buffer.get(raw)
        val decoded: Bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return null
        val degrees = imageInfo.rotationDegrees
        val upright = if (degrees != 0) {
            val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        } else {
            decoded
        }
        val jpeg = VisionFrameStore.encodeForVision(upright)
        val thumbnail = VisionFrameStore.thumbnail(upright)
        if (upright !== decoded) upright.recycle()
        decoded.recycle()
        return jpeg to thumbnail
    }

    companion object {
        /** 3초에 한 장. 너무 자주 찍으면 베터리가 답답하고, 너무 드문면 반응이 굼떠진다. */
        private const val FRAME_INTERVAL_MS = 1_500L

        /** 부른 뒤 3분은 계속 봐서 이어지는 질문엔 바로 답한다(안경이면 와이파이 유지 시간). */
        private const val WARM_WINDOW_MS = 3 * 60_000L
    }
}
