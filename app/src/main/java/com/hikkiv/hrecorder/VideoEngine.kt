package com.hikkiv.hrecorder

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/**
 * SurfaceControl display mirror -> OES texture -> fixed-clock GL loop -> HEVC CBR encoder.
 * Every tick of the loop (1/fps) draws and submits exactly one frame, so output is CFR.
 */
class VideoEngine(
    private val config: RecorderConfig,
    private val sink: MuxerSink,
    private val log: (String) -> Unit
) {

    @Volatile private var running = false
    @Volatile private var videoTrack = -1
    @Volatile private var initError: String? = null

    private var encoder: MediaCodec? = null
    private var renderThread: Thread? = null
    private var drainThread: Thread? = null
    private var frameThread: HandlerThread? = null
    private var stopped = false

    private val initLatch = CountDownLatch(1)
    private val frameAvailable = AtomicBoolean(false)

    val framesRendered = AtomicLong(0)
    val framesSlipped = AtomicLong(0)
    val framesEncoded = AtomicLong(0)

    @Volatile var startNanoTime = 0L

    var outWidth = 0
        private set
    var outHeight = 0
        private set

    /** Returns null on success, or an error message. */
    fun start(): String? {
        val state = SurfaceControlApi.readDisplayState()
        var w = config.width
        var h = config.height
        val wantLandscape = when (config.orientation) {
            1 -> false
            2 -> true
            else -> state.width > state.height
        }
        if (wantLandscape != (w > h)) {
            val t = w; w = h; h = t
        }
        outWidth = w
        outHeight = h
        log("display ${state.width}x${state.height} layerStack=${state.layerStack}, output ${w}x$h")

        val enc = try {
            createEncoderNew(w, h)
        } catch (e: Throwable) {
            return "Encoder setup failed: ${e.message}"
        }
        encoder = enc
        val inputSurface = try {
            enc.createInputSurface()
        } catch (e: Throwable) {
            return "createInputSurface failed: ${e.message}"
        }
        try {
            enc.start()
        } catch (e: Throwable) {
            return "Encoder start failed: ${e.message}"
        }

        running = true
        drainThread = Thread({ drainLoop(enc) }, "hrec-drain").also { it.start() }
        renderThread = Thread({ renderLoop(inputSurface, w, h) }, "hrec-render").also { it.start() }

        if (!initLatch.await(10, TimeUnit.SECONDS)) {
            return "Video init timed out"
        }
        return initError
    }

    fun stop() {
        if (stopped) return
        stopped = true
        running = false
        try {
            renderThread?.join(3000)
        } catch (_: InterruptedException) {
        }
        val enc = encoder
        if (enc != null) {
            try {
                enc.signalEndOfInputStream()
            } catch (_: Throwable) {
            }
            try {
                drainThread?.join(5000)
            } catch (_: InterruptedException) {
            }
            try {
                enc.stop()
            } catch (_: Throwable) {
            }
            try {
                enc.release()
            } catch (_: Throwable) {
            }
        }
        frameThread?.quitSafely()
        log("video stopped: rendered=${framesRendered.get()} slipped=${framesSlipped.get()} encoded=${framesEncoded.get()}")
    }

    // ---------------------------------------------------------------- encoder

    private fun createEncoderNew(w: Int, h: Int): MediaCodec {
        val mime = if (config.codec == 1) "video/avc" else "video/hevc"
        val mtkName = if (config.codec == 1) "OMX.MTK.VIDEO.ENCODER.AVC" else "OMX.MTK.VIDEO.ENCODER.HEVC"
        val names = listOf<String?>(mtkName, null)
        // The requested bitrate mode first; VBR falls back to CBR if the encoder refuses it.
        val modes = if (config.bitrateMode == 1) listOf(1, 0) else listOf(0)
        var lastError: Throwable? = null
        for (name in names) {
            for (mode in modes) {
                for (full in listOf(true, false)) {
                    var codec: MediaCodec? = null
                    try {
                        codec = if (name != null) MediaCodec.createByCodecName(name)
                        else MediaCodec.createEncoderByType(mime)
                        val wanted = if (mode == 1) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                        else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                        val caps = codec.codecInfo.getCapabilitiesForType(mime).encoderCapabilities
                        if (caps != null && !caps.isBitrateModeSupported(wanted)) {
                            throw RuntimeException("bitrate mode ${if (mode == 1) "VBR" else "CBR"} not supported")
                        }
                        codec.configure(buildFormatNew(w, h, mime, mode, full), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        log(
                            "encoder: ${codec.name} $mime ${if (mode == 1) "VBR" else "CBR"} " +
                                "keyframe=${config.keyframeSec}s bframes=${config.bframes} (full options=$full)"
                        )
                        return codec
                    } catch (t: Throwable) {
                        lastError = t
                        log("encoder ${name ?: "default"} mode=$mode full=$full failed: ${t.message}")
                        try {
                            codec?.release()
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }
        throw RuntimeException(lastError?.message ?: "no $mime encoder available")
    }

    private fun buildFormatNew(w: Int, h: Int, mime: String, mode: Int, full: Boolean): MediaFormat {
        val f = MediaFormat.createVideoFormat(mime, w, h)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        f.setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateKbps * 1000)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, config.keyframeSec.coerceAtLeast(1))
        f.setInteger(
            MediaFormat.KEY_BITRATE_MODE,
            if (mode == 1) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
        )
        if (full) {
            f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, if (config.bframes) 2 else 0)
            f.setInteger(MediaFormat.KEY_PRIORITY, 0)
            f.setInteger(MediaFormat.KEY_OPERATING_RATE, config.fps)
            if (config.codec == 1) {
                f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
            }
        }
        return f
    }

    private fun createEncoder(w: Int, h: Int): MediaCodec {
        val names = listOf<String?>("OMX.MTK.VIDEO.ENCODER.HEVC", null)
        var lastError: Throwable? = null
        for (name in names) {
            for (full in listOf(true, false)) {
                var codec: MediaCodec? = null
                try {
                    codec = if (name != null) MediaCodec.createByCodecName(name)
                    else MediaCodec.createEncoderByType("video/hevc")
                    codec.configure(buildFormat(w, h, full), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    log("encoder: ${codec.name} (full options=$full)")
                    return codec
                } catch (t: Throwable) {
                    lastError = t
                    log("encoder ${name ?: "default"} full=$full failed: ${t.message}")
                    try {
                        codec?.release()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        throw RuntimeException(lastError?.message ?: "no HEVC encoder available")
    }

    private fun buildFormat(w: Int, h: Int, full: Boolean): MediaFormat {
        val f = MediaFormat.createVideoFormat("video/hevc", w, h)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        f.setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateKbps * 1000)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        f.setInteger(
            MediaFormat.KEY_BITRATE_MODE,
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
        )
        if (full) {
            f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            f.setInteger(MediaFormat.KEY_PRIORITY, 0)
            f.setInteger(MediaFormat.KEY_OPERATING_RATE, config.fps)
        }
        return f
    }

    private fun drainLoop(enc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val index = enc.dequeueOutputBuffer(info, 100_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    videoTrack = sink.addTrack(enc.outputFormat)
                    log("video track added: ${enc.outputFormat}")
                } else if (index >= 0) {
                    val buf = enc.getOutputBuffer(index)
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (buf != null && info.size > 0 && !isConfig && videoTrack >= 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        sink.write(videoTrack, buf, info)
                        framesEncoded.incrementAndGet()
                    }
                    enc.releaseOutputBuffer(index, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        } catch (t: Throwable) {
            log("drain loop ended: ${t.message}")
        }
    }

    // ----------------------------------------------------------------- render

    private fun renderLoop(inputSurface: Surface, w: Int, h: Int) {
        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var program = 0
        var texId = 0
        var surfaceTexture: SurfaceTexture? = null
        var captureSurface: Surface? = null
        var displayToken: IBinder? = null

        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)

            // ---- EGL
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw RuntimeException("no EGL display")
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                throw RuntimeException("eglInitialize failed")
            }
            val configAttrs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            EGL14.eglChooseConfig(eglDisplay, configAttrs, 0, configs, 0, 1, numConfigs, 0)
            if (numConfigs[0] < 1 || configs[0] == null) throw RuntimeException("no EGL config")
            val eglConfig = configs[0]!!

            eglContext = EGL14.eglCreateContext(
                eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )
            if (eglContext == EGL14.EGL_NO_CONTEXT) throw RuntimeException("eglCreateContext failed")
            eglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay, eglConfig, inputSurface, intArrayOf(EGL14.EGL_NONE), 0
            )
            if (eglSurface == EGL14.EGL_NO_SURFACE) throw RuntimeException("eglCreateWindowSurface failed")
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw RuntimeException("eglMakeCurrent failed")
            }

            // ---- GL program
            program = buildProgram()
            val aPos = GLES20.glGetAttribLocation(program, "aPosition")
            val aTex = GLES20.glGetAttribLocation(program, "aTexCoord")
            val uMat = GLES20.glGetUniformLocation(program, "uTexMatrix")
            val uTex = GLES20.glGetUniformLocation(program, "sTexture")

            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            texId = tex[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            val vertices = floatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            val texCoords = floatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))

            // ---- capture source
            val ft = HandlerThread("hrec-frames").also { it.start() }
            frameThread = ft
            val st = SurfaceTexture(texId)
            st.setDefaultBufferSize(w, h)
            st.setOnFrameAvailableListener({ frameAvailable.set(true) }, Handler(ft.looper))
            surfaceTexture = st
            val cs = Surface(st)
            captureSurface = cs

            var state = SurfaceControlApi.readDisplayState()
            val token = SurfaceControlApi.createDisplay()
            displayToken = token
            SurfaceControlApi.configure(token, cs, state.layerStack, state.width, state.height, w, h)
            log("SurfaceControl display mirrored")

            initLatch.countDown()

            // ---- fixed-clock loop
            val fps = config.fps
            val texMatrix = FloatArray(16)
            var hasFrame = false
            var n = 0L
            val startNs = System.nanoTime()
            startNanoTime = startNs

            while (running) {
                val ptsNs = n * 1_000_000_000L / fps
                sleepUntil(startNs + ptsNs)
                if (!running) break

                if (frameAvailable.getAndSet(false)) {
                    st.updateTexImage()
                    st.getTransformMatrix(texMatrix)
                    hasFrame = true
                }

                GLES20.glViewport(0, 0, w, h)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                if (hasFrame) {
                    GLES20.glUseProgram(program)
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
                    GLES20.glUniform1i(uTex, 0)
                    GLES20.glUniformMatrix4fv(uMat, 1, false, texMatrix, 0)
                    GLES20.glEnableVertexAttribArray(aPos)
                    GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, vertices)
                    GLES20.glEnableVertexAttribArray(aTex)
                    GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 8, texCoords)
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                }

                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
                EGL14.eglSwapBuffers(eglDisplay, eglSurface)
                framesRendered.incrementAndGet()
                n++

                // If we fell behind real time, jump forward on the grid instead of bursting.
                val nowN = (System.nanoTime() - startNs) * fps / 1_000_000_000L
                if (nowN > n) {
                    framesSlipped.addAndGet(nowN - n)
                    n = nowN
                }

                // Follow rotation / resolution changes (twice a second)
                if (n % (fps / 2).coerceAtLeast(1) == 0L) {
                    val now = SurfaceControlApi.readDisplayState()
                    if (now != state) {
                        state = now
                        SurfaceControlApi.configure(token, cs, now.layerStack, now.width, now.height, w, h)
                        log("display changed: ${now.width}x${now.height}")
                    }
                }
            }
        } catch (t: Throwable) {
            val msg = "render loop error: " + t.stackTraceToString()
            log(msg)
            if (initLatch.count > 0) initError = msg.take(400)
        } finally {
            displayToken?.let { SurfaceControlApi.destroyDisplay(it) }
            try { captureSurface?.release() } catch (_: Throwable) {}
            try { surfaceTexture?.release() } catch (_: Throwable) {}
            if (program != 0) try { GLES20.glDeleteProgram(program) } catch (_: Throwable) {}
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                try {
                    EGL14.eglMakeCurrent(
                        eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                    )
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                    EGL14.eglTerminate(eglDisplay)
                } catch (_: Throwable) {
                }
            }
            try { inputSurface.release() } catch (_: Throwable) {}
            initLatch.countDown()
        }
    }

    private fun sleepUntil(targetNs: Long) {
        while (true) {
            val remaining = targetNs - System.nanoTime()
            if (remaining <= 0) return
            if (remaining > 800_000L) {
                LockSupport.parkNanos(remaining - 600_000L)
            } else {
                Thread.yield()
            }
        }
    }

    private fun floatBuffer(data: FloatArray): FloatBuffer {
        val fb = ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        fb.put(data)
        fb.position(0)
        return fb
    }

    private fun buildProgram(): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val msg = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            throw RuntimeException("program link failed: $msg")
        }
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val msg = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw RuntimeException("shader compile failed: $msg")
        }
        return shader
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VERTEX_SHADER = """
            uniform mat4 uTexMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = vec4(texture2D(sTexture, vTexCoord).rgb, 1.0);
            }
        """
    }
}
