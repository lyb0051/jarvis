package com.jarvis.companion

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference

/**
 * 자비스가 마지막으로 본 화면 한 장을 들고 있는 곳.
 *
 * 폰 카메라든 나중에 붙을 안경 스트림이든, 영상을 보는 쪽이 [update]로 프레임을 넣어 두면
 * 자비스는 말을 들을 때 [latestFrame]으로 꺼내 Gemini에 함께 보낸다.
 */
object VisionFrameStore {

    data class Frame(
        val jpeg: ByteArray,
        val capturedAt: Long,
        val source: String
    )

    /** 이보다 오래된 프레임은 '지금 보는 것'으로 쓰지 않는다. */
    const val MAX_AGE_MS = 8_000L

    /** Gemini에 보내기 좋은 크기. 긴 변 기준으로 줄인다. */
    const val MAX_EDGE_PX = 768
    const val JPEG_QUALITY = 70

    /** 화면이 눈에 띄게 바뀌었을 때 알려 줄 곳(자비스 서비스). */
    @Volatile
    var sceneChangeListener: (() -> Unit)? = null

    /** 16x16 흑백 썸네일 평균 차이가 이 값을 넘으면 '장면이 바뀌었다'로 본다. */
    const val THUMB_SIZE = 16
    const val SCENE_CHANGE_THRESHOLD = 18.0

    private var previousThumb: IntArray? = null

    private val latest = AtomicReference<Frame?>(null)

    @Volatile
    private var enabled = false

    /** 0.5.2: '같이 보자'처럼 특정 출처(안경)만 자비스의 눈으로 쓰는 동안 다른 출처(폰 카메라) 프레임을 막는다. null이면 제한 없음. */
    @Volatile
    private var preferredSource: String? = null

    fun setEnabled(value: Boolean) {
        // 안경 공유 중에는 폰 카메라가 꺼지며 enabled=false를 불러도 안경 프레임 저장소는 살려 둔다.
        if (!value && preferredSource != null) return
        enabled = value
        if (!value) {
            latest.set(null)
            previousThumb = null
        }
    }

    fun isEnabled(): Boolean = enabled

    /** 안경 공유 중에는 "안경"만 이 저장소에 프레임을 올릴 수 있다. null로 풀면 원래대로. */
    fun setPreferredSource(source: String?) {
        preferredSource = source
        if (source != null) {
            enabled = true
            previousThumb = null
        }
    }

    fun preferredSource(): String? = preferredSource

    /**
     * 새 프레임을 올리고, 지난 프레임과 비교해 장면이 눈에 띄게 바뀌었으면 리스너를 부른다.
     * thumbnail을 주지 않으면(안경 스트림 등) 변화 감지는 건너뛴다.
     */
    fun update(jpeg: ByteArray, source: String, thumbnail: IntArray? = null): Boolean {
        if (!enabled) return false
        val pref = preferredSource
        if (pref != null && source != pref) return false
        latest.set(Frame(jpeg = jpeg, capturedAt = System.currentTimeMillis(), source = source))
        val thumb = thumbnail ?: return false
        val previous = previousThumb
        previousThumb = thumb
        if (previous == null) return false
        if (meanDiff(previous, thumb) < SCENE_CHANGE_THRESHOLD) return false
        sceneChangeListener?.invoke()
        return true
    }

    fun clear() {
        if (preferredSource != null) return
        latest.set(null)
    }

    /**
     * 0.4.8 눈은 필요할 때만: "지금 한 장 찍어 줘"를 카메라 쪽(폰 카메라, 나중엔 안경)에 전한다.
     * 카메라 쪽이 [freshRequester]를 등록해 두면, 부르는 순간 바로 찍고 잠깐(몇 분) 깨어 있는다.
     * 안경이면 이때 와이파이를 켜고 몇 분 유지하는 식으로 쓴다.
     */
    @Volatile
    var freshRequester: (() -> Unit)? = null

    fun requestFresh() {
        try {
            freshRequester?.invoke()
        } catch (_: Exception) {
        }
    }

    /** 최근에 본 한 장. 없거나 너무 오래됐으면 null. */
    fun latestFrame(maxAgeMs: Long = MAX_AGE_MS): Frame? {
        if (!enabled) return null
        val frame = latest.get() ?: return null
        return if (System.currentTimeMillis() - frame.capturedAt <= maxAgeMs) frame else null
    }

    /** 카메라가 준 비트맵을 용량 작은 JPEG로 줄인다. */
    fun encodeForVision(bitmap: Bitmap): ByteArray {
        val longEdge = maxOf(bitmap.width, bitmap.height)
        val scaled = if (longEdge > MAX_EDGE_PX) {
            val ratio = MAX_EDGE_PX.toFloat() / longEdge
            val width = (bitmap.width * ratio).toInt().coerceAtLeast(1)
            val height = (bitmap.height * ratio).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, width, height, true)
        } else {
            bitmap
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        if (scaled !== bitmap) scaled.recycle()
        return out.toByteArray()
    }

    fun decodeJpeg(jpeg: ByteArray): Bitmap? = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)

    /** 비트맵을 16x16 흑백 썸네일로 줄인다. 화면 변화 감지용. */
    fun thumbnail(bitmap: Bitmap): IntArray {
        val small = Bitmap.createScaledBitmap(bitmap, THUMB_SIZE, THUMB_SIZE, true)
        val pixels = IntArray(THUMB_SIZE * THUMB_SIZE)
        small.getPixels(pixels, 0, THUMB_SIZE, 0, 0, THUMB_SIZE, THUMB_SIZE)
        if (small !== bitmap) small.recycle()
        val gray = IntArray(pixels.size)
        for (i in pixels.indices) {
            val pixel = pixels[i]
            val red = (pixel shr 16) and 0xFF
            val green = (pixel shr 8) and 0xFF
            val blue = pixel and 0xFF
            gray[i] = (red * 299 + green * 587 + blue * 114) / 1000
        }
        return gray
    }

    private fun meanDiff(a: IntArray, b: IntArray): Double {
        if (a.size != b.size || a.isEmpty()) return 0.0
        var sum = 0.0
        for (i in a.indices) sum += kotlin.math.abs(a[i] - b[i])
        return sum / a.size
    }
}
