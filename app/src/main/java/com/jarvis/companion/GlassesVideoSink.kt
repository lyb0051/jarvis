package com.jarvis.companion

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 0.5.2 안경 영상 프레임 받기.
 *
 * MediaPlayer(안경 RTSP 스트림)가 화면을 그리는 곳(Surface)을 우리가 만든 SurfaceTexture로 받아서,
 * EGL/GLES로 읽어 Bitmap으로 꺼낸다. 앱 화면(TextureView)을 거치지 않으므로 앱 화면이 꺼져 있어도
 * 프레임을 계속 받아 제미나이에게 넘길 수 있다.
 *
 * 모든 GL 호출은 전용 스레드 "jarvis-glasses-video" 하나에서만 한다(MediaPlayer 쪽 콜백은 핸들러로 들어온다).
 */
class GlassesVideoSink(
    private val width: Int = 640,
    private val height: Int = 480,
    private val minReadIntervalMs: Long = 70L,
    private val onFrame: (Bitmap) -> Unit
) {

    private val thread = HandlerThread("jarvis-glasses-video")
    private var handler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var textureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null

    private var program = 0
    private var aPos = 0
    private var aTex = 0
    private var uStMatrix = 0
    private var sTex = 0

    private lateinit var posBuffer: FloatBuffer
    private lateinit var texBuffer: FloatBuffer
    private val stMatrix = FloatArray(16)
    private var readBuffer: ByteBuffer? = null
    private var lastReadAt = 0L
    private var lastVideoW = width
    private var lastVideoH = height

    @Volatile
    private var running = false

    private var frameCount = 0L

    @Volatile
    var lastFrameAt: Long = 0L
        private set

    val framesReceived: Long
        get() = frameCount

    /** 전용 스레드에서 EGL을 준비하고 MediaPlayer가 그릴 Surface를 돌려준다. 실패하면 null. */
    fun start(): Surface? {
        thread.start()
        val h = Handler(thread.looper)
        handler = h
        val ready = CountDownLatch(1)
        h.post {
            try {
                running = initGl()
            } catch (_: Exception) {
                running = false
            }
            ready.countDown()
        }
        try {
            if (!ready.await(3, TimeUnit.SECONDS) || !running) {
                stop()
                return null
            }
        } catch (_: Exception) {
            stop()
            return null
        }
        return surface
    }

    /** SurfaceTexture 기본 버퍼 크기를 영상 크기에 맞춘다(MediaPlayer video size 콜백에서 부른다). */
    fun setVideoSize(videoW: Int, videoH: Int) {
        if (videoW <= 0 || videoH <= 0) return
        h()?.post {
            if (videoW == lastVideoW && videoH == lastVideoH) return@post
            lastVideoW = videoW
            lastVideoH = videoH
            surfaceTexture?.setDefaultBufferSize(videoW, videoH)
        }
    }

    fun stop() {
        val h = handler
        if (h != null) {
            val done = CountDownLatch(1)
            h.post {
                releaseGl()
                done.countDown()
            }
            try {
                done.await(1, TimeUnit.SECONDS)
            } catch (_: Exception) {
            }
            h.removeCallbacksAndMessages(null)
        }
        handler = null
        running = false
        try {
            thread.quitSafely()
        } catch (_: Exception) {
        }
    }

    private fun h(): Handler? = handler

    private fun initGl(): Boolean {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return false
        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, num, 0) || num[0] <= 0) return false
        val config = configs[0] ?: return false
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) return false
        val surfAttribs = intArrayOf(
            EGL14.EGL_WIDTH, width,
            EGL14.EGL_HEIGHT, height,
            EGL14.EGL_NONE
        )
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, config, surfAttribs, 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) return false
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        textureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val vs = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        if (vs == 0 || fs == 0) return false
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val linkOk = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkOk, 0)
        if (linkOk[0] != 1) return false
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        uStMatrix = GLES20.glGetUniformLocation(program, "uStMatrix")
        sTex = GLES20.glGetUniformLocation(program, "sTex")

        posBuffer = floatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        texBuffer = floatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
        readBuffer = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN)

        val st = SurfaceTexture(textureId)
        st.setDefaultBufferSize(lastVideoW, lastVideoH)
        st.setOnFrameAvailableListener({ onFrameAvailable() }, h())
        surfaceTexture = st
        surface = Surface(st)
        return true
    }

    private fun onFrameAvailable() {
        if (!running) return
        val st = surfaceTexture ?: return
        try {
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
        } catch (_: Exception) {
            return
        }
        frameCount++
        lastFrameAt = System.currentTimeMillis()
        val now = System.currentTimeMillis()
        if (now - lastReadAt < minReadIntervalMs) return
        lastReadAt = now
        val bmp = drawAndRead() ?: return
        try {
            onFrame(bmp)
        } catch (_: Exception) {
        }
    }

    private fun drawAndRead(): Bitmap? {
        val buf = readBuffer ?: return null
        try {
            GLES20.glViewport(0, 0, width, height)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glUniform1i(sTex, 0)
            GLES20.glUniformMatrix4fv(uStMatrix, 1, false, stMatrix, 0)
            posBuffer.position(0)
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, posBuffer)
            texBuffer.position(0)
            GLES20.glEnableVertexAttribArray(aTex)
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 8, texBuffer)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(aPos)
            GLES20.glDisableVertexAttribArray(aTex)
            GLES20.glFinish()
            buf.position(0)
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            buf.position(0)
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(buf)
            return bmp
        } catch (_: Exception) {
            return null
        }
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] != 1) {
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun floatBuffer(values: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(values)
            position(0)
        }

    private fun releaseGl() {
        running = false
        try {
            surface?.release()
        } catch (_: Exception) {
        }
        surface = null
        try {
            surfaceTexture?.setOnFrameAvailableListener(null)
            surfaceTexture?.release()
        } catch (_: Exception) {
        }
        surfaceTexture = null
        if (program != 0) {
            try {
                GLES20.glDeleteProgram(program)
            } catch (_: Exception) {
            }
            program = 0
        }
        if (textureId != 0) {
            try {
                GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
            } catch (_: Exception) {
            }
            textureId = 0
        }
        try {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        } catch (_: Exception) {
        }
        if (eglSurface != EGL14.EGL_NO_SURFACE) {
            try {
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
            } catch (_: Exception) {
            }
            eglSurface = EGL14.EGL_NO_SURFACE
        }
        if (eglContext != EGL14.EGL_NO_CONTEXT) {
            try {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
            } catch (_: Exception) {
            }
            eglContext = EGL14.EGL_NO_CONTEXT
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                EGL14.eglTerminate(eglDisplay)
            } catch (_: Exception) {
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    companion object {
        private const val VERTEX_SHADER =
            "attribute vec4 aPos;\n" +
                "attribute vec4 aTex;\n" +
                "uniform mat4 uStMatrix;\n" +
                "varying vec2 vTex;\n" +
                "void main() {\n" +
                "  gl_Position = aPos;\n" +
                "  vTex = (uStMatrix * aTex).xy;\n" +
                "}\n"

        private const val FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;\n" +
                "varying vec2 vTex;\n" +
                "uniform samplerExternalOES sTex;\n" +
                "void main() {\n" +
                "  gl_FragColor = texture2D(sTex, vTex);\n" +
                "}\n"
    }
}
