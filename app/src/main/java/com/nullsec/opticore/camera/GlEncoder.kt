package com.nullsec.opticore.camera

import android.graphics.SurfaceTexture
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 带实时调色的录像管线。
 *
 * 相机出一路 SurfaceTexture 到这个类自己的 EGL 上下文，片元着色器套用与取景器
 * 同一套曝光/对比/饱和/色温/3D LUT，再渲染进 MediaCodec 的输入 Surface，
 * 最后和 AudioRecord 的 AAC 一起封进 MediaMuxer。
 *
 * 和取景器完全独立：编码器有自己的 display/context/config，不碰 GLSurfaceView 的
 * 内部 EGL 状态，所以预览那条链路无论怎样都不会被录像拖垮。
 */
class GlEncoder(
    private val srcW: Int,
    private val srcH: Int,
    private val outW: Int,
    private val outH: Int,
    private val fps: Int,
    private val bitrate: Int,
    private val lut: FloatArray?,
    private val exposure: Float,
    private val contrast: Float,
    private val saturation: Float,
    private val temp: Float,
    private val tint: Float,
    private val withAudio: Boolean
) {

    var cameraSurface: Surface? = null
        private set

    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var cfg: EGLConfig? = null
    private var encSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var vCodec: MediaCodec? = null
    private var aCodec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var codecSurface: Surface? = null

    private var surfaceTexture: SurfaceTexture? = null
    private var texId = 0
    private var program = 0
    private var vbo = 0
    private var lutTex = 0
    private var lutReady = false

    private var uTexMatrix = -1
    private var uUvScale = -1
    private var uTex = -1
    private var uLut = -1
    private var uLutOn = -1
    private var uExposure = -1
    private var uContrast = -1
    private var uSat = -1
    private var uTemp = -1
    private var uTint = -1

    private val texMatrix = FloatArray(16)
    private var baseTs = -1L

    private var vTrack = -1
    private var aTrack = -1
    private var muxerStarted = false
    private var audioActive = false
    private val lock = Object()

    @Volatile private var running = false
    @Volatile private var videoEos = false
    @Volatile private var closing = false

    private var audioThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var outFile: File? = null

    fun open(target: File): Boolean {
        outFile = target
        thread = HandlerThread("oc-enc").also { it.start() }
        handler = Handler(thread!!.looper)
        val latch = CountDownLatch(1)
        var ok = false
        handler!!.post {
            ok = runCatching { setup(target) }.getOrDefault(false)
            latch.countDown()
        }
        latch.await(3000, TimeUnit.MILLISECONDS)
        if (!ok) close()
        return ok
    }

    // ------------------------------------------------------------ 初始化

    private fun setup(target: File): Boolean {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (dpy == EGL14.EGL_NO_DISPLAY) return false
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) return false

        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_NONE
        )
        val cfgArr = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (!EGL14.eglChooseConfig(dpy, attribs, 0, cfgArr, 0, 1, num, 0) || num[0] < 1) return false
        cfg = cfgArr[0]

        ctx = EGL14.eglCreateContext(
            dpy, cfg,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
        )
        if (ctx == EGL14.EGL_NO_CONTEXT) return false

        // 视频编码器
        val vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH)
        vf.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        vf.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        vf.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        vf.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        vf.setInteger(
            MediaFormat.KEY_BITRATE_MODE,
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        )
        val vc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        vc.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codecSurface = vc.createInputSurface()
        vc.start()
        vCodec = vc

        encSurface = EGL14.eglCreateWindowSurface(
            dpy, cfg, codecSurface, intArrayOf(EGL14.EGL_NONE), 0
        )
        if (encSurface == EGL14.EGL_NO_SURFACE) return false
        if (!EGL14.eglMakeCurrent(dpy, encSurface, encSurface, ctx)) return false

        muxer = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        buildGl()
        buildCameraSurface()

        if (withAudio) startAudio()
        running = true
        return true
    }

    private fun buildGl() {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        texId = ids[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val quad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val buf: ByteBuffer = ByteBuffer.allocateDirect(quad.size * 4).order(ByteOrder.nativeOrder())
        val fb = buf.asFloatBuffer()
        fb.put(quad).position(0)
        GLES30.glGenBuffers(1, ids, 0)
        vbo = ids[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quad.size * 4, fb, GLES30.GL_STATIC_DRAW)

        program = link(VERTEX, FRAGMENT)
        if (program == 0) error("shader")

        uTexMatrix = GLES30.glGetUniformLocation(program, "uTexMatrix")
        uUvScale = GLES30.glGetUniformLocation(program, "uUvScale")
        uTex = GLES30.glGetUniformLocation(program, "uTex")
        uLut = GLES30.glGetUniformLocation(program, "uLut")
        uLutOn = GLES30.glGetUniformLocation(program, "uLutOn")
        uExposure = GLES30.glGetUniformLocation(program, "uExposure")
        uContrast = GLES30.glGetUniformLocation(program, "uContrast")
        uSat = GLES30.glGetUniformLocation(program, "uSat")
        uTemp = GLES30.glGetUniformLocation(program, "uTemp")
        uTint = GLES30.glGetUniformLocation(program, "uTint")

        uploadLut()
    }

    private fun uploadLut() {
        val l = lut ?: return
        if (l.size < 24) return
        val n = l.size / 3
        val s = Math.round(Math.cbrt(n.toDouble())).toInt()
        if (s < 2 || s * s * s != n) return
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        lutTex = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
        val fb: ByteBuffer = ByteBuffer.allocateDirect(l.size * 4).order(ByteOrder.nativeOrder())
        fb.asFloatBuffer().put(l).position(0)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB16F, s, s, s, 0,
            GLES30.GL_RGB, GLES30.GL_FLOAT, fb
        )
        if (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
            lutReady = false
            return
        }
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        lutReady = true
    }

    private fun buildCameraSurface() {
        val st = SurfaceTexture(texId)
        st.setDefaultBufferSize(srcW, srcH)
        st.setOnFrameAvailableListener { handler?.post { renderFrame() } }
        surfaceTexture = st
        cameraSurface = Surface(st)
    }

    // ------------------------------------------------------------ 每帧

    private fun renderFrame() {
        if (!running || closing) return
        val st = surfaceTexture ?: return
        runCatching { st.updateTexImage() }.onFailure { return }
        st.getTransformMatrix(texMatrix)

        GLES30.glViewport(0, 0, outW, outH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES30.glUniform1i(uTex, 0)
        GLES30.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES30.glUniform1f(uExposure, exposure)
        GLES30.glUniform1f(uContrast, contrast)
        GLES30.glUniform1f(uSat, saturation)
        GLES30.glUniform1f(uTemp, temp)
        GLES30.glUniform1f(uTint, tint)

        if (lutReady) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
            GLES30.glUniform1i(uLut, 1)
            GLES30.glUniform1f(uLutOn, 1f)
        } else {
            GLES30.glUniform1f(uLutOn, 0f)
        }

        val viewAspect = outW.toFloat() / outH.toFloat()
        val texAspect = srcW.toFloat() / srcH.toFloat()
        val k = if (texAspect > viewAspect) viewAspect / texAspect else texAspect / viewAspect
        val sx = if (texAspect > viewAspect) k else 1f
        val sy = if (texAspect > viewAspect) 1f else k
        GLES30.glUniform2f(uUvScale, sx, sy)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)

        val ts = st.timestamp
        if (baseTs < 0) baseTs = if (ts > 0) ts else System.nanoTime()
        val pts = if (ts > 0) (ts - baseTs).coerceAtLeast(0L) else 0L
        EGLExt.eglPresentationTimeANDROID(dpy, encSurface, pts)
        EGL14.eglSwapBuffers(dpy, encSurface)

        drainVideo(false)
    }

    // ------------------------------------------------------------ 音频

    private fun startAudio() {
        if (closing) return
        val minBuf = AudioRecord.getMinBufferSize(
            44100, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return
        val rec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER, 44100,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 4
            )
        }.getOrNull() ?: return
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return }

        val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 44100, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 96000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val ac = runCatching { MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC) }
            .getOrNull() ?: run { rec.release(); return }
        if (runCatching { ac.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }.isFailure) {
            ac.release(); rec.release(); return
        }
        if (runCatching { ac.start() }.isFailure) { ac.release(); rec.release(); return }

        aCodec = ac
        audioRecord = rec
        audioActive = true
        runCatching { rec.startRecording() }

        audioThread = Thread {
            val buf = ByteArray(minBuf * 2)
            var total = 0L
            try {
                while (running && !closing) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    val idx = ac.dequeueInputBuffer(8000)
                    if (idx >= 0) {
                        val ib = ac.getInputBuffer(idx)
                        if (ib != null) {
                            ib.clear()
                            ib.put(buf, 0, n)
                            ac.queueInputBuffer(idx, 0, n, total * 1_000_000L / 44100, 0)
                            total += n / 2
                        }
                    }
                    drainAudio(false)
                }
            } catch (_: Throwable) {
            }
        }.also { it.start() }
    }

    private fun drainAudio(untilEos: Boolean) {
        val ac = aCodec ?: return
        val info = MediaCodec.BufferInfo()
        var guard = 0
        while (guard++ < 400) {
            val idx = ac.dequeueOutputBuffer(info, if (untilEos) 10000 else 0)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!untilEos) return
                continue
            }
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(lock) {
                    if (!muxerStarted) {
                        aTrack = muxer?.addTrack(ac.outputFormat) ?: -1
                        tryStartMuxer()
                    }
                }
                continue
            }
            if (idx < 0) continue
            if (info.size > 0) {
                val ob = ac.getOutputBuffer(idx)
                synchronized(lock) {
                    if (muxerStarted && aTrack >= 0 && ob != null) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        runCatching { muxer?.writeSampleData(aTrack, ob, info) }
                    }
                }
            }
            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            ac.releaseOutputBuffer(idx, false)
            if (eos) return
        }
    }

    // ------------------------------------------------------------ 视频出队

    private fun drainVideo(untilEos: Boolean) {
        val vc = vCodec ?: return
        val info = MediaCodec.BufferInfo()
        var guard = 0
        while (guard++ < 600) {
            val idx = vc.dequeueOutputBuffer(info, if (untilEos) 10000 else 0)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!untilEos) return
                continue
            }
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(lock) {
                    if (!muxerStarted) {
                        vTrack = muxer?.addTrack(vc.outputFormat) ?: -1
                        tryStartMuxer()
                    }
                }
                continue
            }
            if (idx < 0) continue
            if (info.size > 0) {
                val ob = vc.getOutputBuffer(idx)
                synchronized(lock) {
                    if (muxerStarted && vTrack >= 0 && ob != null) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        runCatching { muxer?.writeSampleData(vTrack, ob, info) }
                    }
                }
            }
            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            vc.releaseOutputBuffer(idx, false)
            if (eos) { videoEos = true; return }
        }
    }

    /** 视频轨与音频轨都就位后才启动封装。 */
    private fun tryStartMuxer() {
        if (muxerStarted) return
        if (vTrack < 0) return
        if (audioActive && aTrack < 0) return
        runCatching {
            muxer?.start()
            muxerStarted = true
        }
    }

    // ------------------------------------------------------------ 收尾

    fun close(): File? {
        if (closing) return outFile
        closing = true
        running = false

        runCatching { audioRecord?.stop() }
        audioThread?.let { runCatching { it.join(800) } }
        runCatching { audioRecord?.release() }
        audioRecord = null

        val ac = aCodec
        if (ac != null) {
            runCatching {
                val idx = ac.dequeueInputBuffer(20000)
                if (idx >= 0) ac.queueInputBuffer(
                    idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            }
            drainAudio(true)
            runCatching { ac.stop() }
            runCatching { ac.release() }
            aCodec = null
        }

        // 视频 EOS 需要 GL 线程到场，这里直接在当前线程自己收尾
        val latch = CountDownLatch(1)
        handler?.post {
            runCatching {
                val vc = vCodec ?: return@runCatching
                val idx = vc.dequeueInputBuffer(20000)
                if (idx >= 0) vc.queueInputBuffer(
                    idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
                var spin = 0
                while (!videoEos && spin++ < 200) drainVideo(true)
            }
            latch.countDown()
        }
        latch.await(2500, TimeUnit.MILLISECONDS)

        runCatching { vCodec?.stop() }
        runCatching { vCodec?.release() }
        vCodec = null

        synchronized(lock) {
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            muxer = null
            muxerStarted = false
        }

        handler?.post {
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (encSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, encSurface)
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)
                EGL14.eglTerminate(dpy)
            }
        }
        thread?.quitSafely()
        thread = null
        handler = null
        dpy = EGL14.EGL_NO_DISPLAY
        encSurface = EGL14.EGL_NO_SURFACE
        ctx = EGL14.EGL_NO_CONTEXT

        surfaceTexture?.release()
        surfaceTexture = null
        cameraSurface?.release()
        cameraSurface = null
        runCatching { codecSurface?.release() }
        codecSurface = null

        return outFile?.takeIf { it.exists() && it.length() > 1024 }
    }

    // ------------------------------------------------------------ shader

    private fun link(vertex: String, fragment: String): Int {
        val vs = compile(GLES30.GL_VERTEX_SHADER, vertex)
        val fs = compile(GLES30.GL_FRAGMENT_SHADER, fragment)
        if (vs == 0 || fs == 0) return 0
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vs)
        GLES30.glAttachShader(p, fs)
        GLES20.glBindAttribLocation(p, 0, "aPos")
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        return if (ok[0] == 0) 0 else p
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        return if (ok[0] == 0) 0 else s
    }

    companion object {
        private const val VERTEX = """#version 300 es
layout(location=0) in vec2 aPos;
uniform mat4 uTexMatrix;
uniform vec2 uUvScale;
out vec2 vUv;
void main(){
    vec2 uv0 = aPos * 0.5 + 0.5;
    vec4 t = uTexMatrix * vec4(uv0, 0.0, 1.0);
    vUv = (t.xy - 0.5) * uUvScale + 0.5;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        private const val FRAGMENT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform sampler3D uLut;
uniform float uExposure, uContrast, uSat, uTemp, uTint, uLutOn;
in vec2 vUv;
out vec4 fragColor;
float luma(vec3 c){ return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
void main(){
    vec3 c = texture(uTex, vUv).rgb * uExposure;
    c = (c - 0.5) * (1.0 + uContrast) + 0.5;
    float y = luma(c);
    c = mix(vec3(y), c, uSat);
    c.r *= 1.0 + 0.15 * uTemp;
    c.b *= 1.0 - 0.15 * uTemp;
    c.g *= 1.0 + 0.10 * uTint;
    c = clamp(c, 0.0, 1.0);
    if (uLutOn > 0.5) c = texture(uLut, c).rgb;
    fragColor = vec4(c, 1.0);
}
"""
    }
}