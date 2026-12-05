package com.nullsec.opticore.gl

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Log
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * 取景器。
 *
 * 硬性约束：SurfaceTexture 先建，着色器后编。相机链路只依赖 Surface，
 * 不依赖渲染程序——着色器挂了也得能出画面、能拍照，所以编译失败只降级、不中断。
 */
class PreviewView(context: Context) : GLSurfaceView(context) {

    interface Listener {
        fun onSurfaceReady(surface: Surface)
        fun onHistogram(bins: IntArray)
        fun onGlError(message: String)
        /** 肤色像素占比，用于人像/物体倾向自适应。 */
        fun onScene(skinRatio: Float) {}
    }

    var listener: Listener? = null
    val renderer = Renderer()

    var previewSize: Size = Size(1280, 720)
        set(value) {
            field = value
            queueEvent { renderer.setSize(value) }
        }

    @Volatile var exposure = 1f
    @Volatile var contrast = 0f
    @Volatile var saturation = 1f
    @Volatile var temp = 0f

    /** 局部对比（边缘感知，只动亮度），0 = 关。 */
    @Volatile var clarity = 0f
    @Volatile var tint = 0f
    @Volatile var peaking = false
    @Volatile var zebra = false
    @Volatile var falseColor = false
    @Volatile var zebraThreshold = 0.92f
    @Volatile var mirror = false
    /** 与相机裁剪倍率一致的预览放大。 */
    @Volatile var zoom = 1f
    /** 相对 SurfaceTexture 自带变换的额外旋转，用于横屏补偿。 */
    @Volatile var extraRot = 0

    fun setLut(lut: FloatArray?) = queueEvent { renderer.uploadLut(lut) }

    /** 把调色后的帧同时送进 MediaRecorder 的输入面，实现录像带滤镜。 */
    fun attachRecorder(surface: Surface, w: Int, h: Int, done: (Boolean) -> Unit) {
        queueEvent {
            val ok = renderer.attachRecorder(surface, w, h)
            post { done(ok) }
        }
    }

    fun detachRecorder() = queueEvent { renderer.detachRecorder() }

    /** 停录像前调用：等 GL 线程真的放开这个面，避免编码器写已释放的缓冲。 */
    fun detachRecorderSync() {
        val latch = java.util.concurrent.CountDownLatch(1)
        queueEvent {
            runCatching { renderer.detachRecorder() }
            latch.countDown()
        }
        runCatching { latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    fun cameraSurfaceOrNull(): Surface? = renderer.currentSurface()

    /** 每来一帧 +1，上层据此判断取景是不是卡住了。 */
    @Volatile var frameStamp = 0L
        private set

    init {
        setEGLContextClientVersion(3)
        preserveEGLContextOnPause = true
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    inner class Renderer : GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

        private var cameraTex = 0
        private var surfaceTexture: SurfaceTexture? = null
        private var cameraSurface: Surface? = null

        private var program = 0
        private var simpleProgram = false
        private var vbo = 0
        private var lutTex = 0
        private var lutReady = false
        private var fbo = 0
        private var fboTex = 0
        private var fboReady = false

        private var uTexMatrix = -1
        private var uUvScale = -1
        private var uUvOffset = -1
        private var uRot = -1
        private var uExposure = -1
        private var uContrast = -1
        private var uSat = -1
        private var uTemp = -1
        private var uClarity = -1
        private var uFalse = -1
        private var uTint = -1
        private var uPeaking = -1
        private var uZebra = -1
        private var uZebraTh = -1
        private var uLutOn = -1
        private var uTexel = -1
        private var uFlip = -1

        private var size = Size(1280, 720)

        // 录像输出面：与预览共用同一 EGLContext，纹理无需跨上下文
        private var recEgl: android.opengl.EGLSurface? = null
        private var recW = 0
        private var recH = 0

        fun attachRecorder(surface: Surface, w: Int, h: Int): Boolean {
            detachRecorder()
            val dpy = EGL14.eglGetCurrentDisplay()
            val ctx = EGL14.eglGetCurrentContext()
            if (dpy == EGL14.EGL_NO_DISPLAY || ctx == EGL14.EGL_NO_CONTEXT) {
                report("录像面挂接失败：无当前 EGL 上下文")
                return false
            }
            val id = IntArray(1)
            if (!EGL14.eglQueryContext(dpy, ctx, EGL14.EGL_CONFIG_ID, id, 0)) {
                report("录像面挂接失败：取不到 EGL 配置")
                return false
            }
            val cfgs = arrayOfNulls<android.opengl.EGLConfig>(1)
            val n = IntArray(1)
            if (!EGL14.eglChooseConfig(
                    dpy, intArrayOf(EGL14.EGL_CONFIG_ID, id[0], EGL14.EGL_NONE), 0, cfgs, 0, 1, n, 0
                ) || n[0] == 0 || cfgs[0] == null
            ) {
                report("录像面挂接失败：配置不匹配")
                return false
            }
            val surf = EGL14.eglCreateWindowSurface(dpy, cfgs[0], surface, intArrayOf(EGL14.EGL_NONE), 0)
            if (surf == null || surf == EGL14.EGL_NO_SURFACE) {
                report("录像面创建失败：" + EGL14.eglGetError())
                return false
            }
            recEgl = surf
            recW = w
            recH = h
            return true
        }

        fun detachRecorder() {
            val s = recEgl ?: return
            runCatching { EGL14.eglDestroySurface(EGL14.eglGetCurrentDisplay(), s) }
            recEgl = null
            recW = 0
            recH = 0
        }
        private val texMatrix = FloatArray(16)

        private val histW = 160
        private val histH = 90
        private val histBuf: ByteBuffer =
            ByteBuffer.allocateDirect(histW * histH * 4).order(ByteOrder.nativeOrder())
        private val histBins = IntArray(1024)
        private var lastHist = 0L

        fun currentSurface(): Surface? = cameraSurface

        fun setSize(s: Size) {
            size = s
            surfaceTexture?.setDefaultBufferSize(s.width, s.height)
        }

        private fun report(msg: String) {
            Log.e("OptiCore", msg)
            post { listener?.onGlError(msg) }
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            // 旋转/切后台会重建窗口面：旧 SurfaceTexture 必须放掉，
            // 否则相机会一直写进已经没人渲染的那张纹理，画面就定格在最后一帧。
            surfaceTexture?.let {
                runCatching { it.setOnFrameAvailableListener(null) }
                runCatching { it.release() }
            }
            cameraSurface?.let { runCatching { it.release() } }
            surfaceTexture = null
            cameraSurface = null

            // 1) 相机纹理与表面先落地
            val tex = IntArray(1)
            GLES30.glGenTextures(1, tex, 0)
            cameraTex = tex[0]
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTex)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            val st = SurfaceTexture(cameraTex)
            st.setDefaultBufferSize(size.width, size.height)
            st.setOnFrameAvailableListener(this)
            surfaceTexture = st
            cameraSurface = Surface(st)

            // 2) 几何缓冲
            val quad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
            val buf: FloatBuffer = ByteBuffer.allocateDirect(quad.size * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
            buf.put(quad).position(0)
            val ids = IntArray(1)
            GLES30.glGenBuffers(1, ids, 0)
            vbo = ids[0]
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quad.size * 4, buf, GLES30.GL_STATIC_DRAW)

            // 3) 渲染程序：完整版 -> 基础版 -> 只清屏
            program = link(VERTEX_SRC, FRAGMENT_SRC, false)
            simpleProgram = false
            if (program == 0) {
                program = link(VERTEX_SIMPLE, FRAGMENT_SIMPLE, true)
                simpleProgram = true
            }
            if (program == 0) {
                report("着色器不可用，预览降级；拍摄链路不受影响")
            } else {
                cacheUniforms()
            }

            buildHistFbo()
            uploadLut(null)

            post { listener?.onSurfaceReady(cameraSurface!!) }
        }

        private fun cacheUniforms() {
            uTexMatrix = GLES30.glGetUniformLocation(program, "uTexMatrix")
            uUvScale = GLES30.glGetUniformLocation(program, "uUvScale")
            uUvOffset = GLES30.glGetUniformLocation(program, "uUvOffset")
            uRot = GLES30.glGetUniformLocation(program, "uRot")
            uExposure = GLES30.glGetUniformLocation(program, "uExposure")
            uContrast = GLES30.glGetUniformLocation(program, "uContrast")
            uSat = GLES30.glGetUniformLocation(program, "uSat")
            uTemp = GLES30.glGetUniformLocation(program, "uTemp")
            uClarity = GLES30.glGetUniformLocation(program, "uClarity")
            uFalse = GLES30.glGetUniformLocation(program, "uFalse")
            uTint = GLES30.glGetUniformLocation(program, "uTint")
            uPeaking = GLES30.glGetUniformLocation(program, "uPeaking")
            uZebra = GLES30.glGetUniformLocation(program, "uZebra")
            uZebraTh = GLES30.glGetUniformLocation(program, "uZebraTh")
            uLutOn = GLES30.glGetUniformLocation(program, "uLutOn")
            uTexel = GLES30.glGetUniformLocation(program, "uTexel")
            uFlip = GLES30.glGetUniformLocation(program, "uFlip")
        }

        private fun buildHistFbo() {
            val ids = IntArray(2)
            GLES30.glGenTextures(1, ids, 0)
            fboTex = ids[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTex)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, histW, histH, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glGenFramebuffers(1, ids, 1)
            fbo = ids[1]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, fboTex, 0
            )
            fboReady = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) ==
                    GLES30.GL_FRAMEBUFFER_COMPLETE
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        }

        fun uploadLut(lut: FloatArray?) {
            if (lutTex == 0) {
                val ids = IntArray(1)
                GLES30.glGenTextures(1, ids, 0)
                lutTex = ids[0]
            }
            lutReady = false
            if (lut == null || lut.size < 24) return
            val n = lut.size / 3
            val s = Math.round(Math.cbrt(n.toDouble())).toInt()
            if (s < 2 || s * s * s != n) return

            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
                // 丢弃历史错误，确保下面读到的是本次结果
            }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
            val fb = ByteBuffer.allocateDirect(lut.size * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
            fb.put(lut).position(0)
            GLES30.glTexImage3D(
                GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB16F, s, s, s, 0,
                GLES30.GL_RGB, GLES30.GL_FLOAT, fb
            )
            if (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
                report("3D LUT 纹理不被支持，滤镜仅作用于成片")
                return
            }
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
            lutReady = true
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            GLES30.glViewport(0, 0, width, height)
        }

        override fun onFrameAvailable(st: SurfaceTexture?) {
            frameStamp++
            requestRender()
        }

        override fun onDrawFrame(gl: GL10?) {
            val st = surfaceTexture ?: return
            runCatching { st.updateTexImage() }
            st.getTransformMatrix(texMatrix)

            drawScene(0, width, height)
            teeFrame(st)

            val now = System.currentTimeMillis()
            if (now - lastHist > 150 && fboReady && program != 0) {
                lastHist = now
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
                drawScene(fbo, histW, histH)
                histBuf.position(0)
                GLES30.glReadPixels(0, 0, histW, histH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, histBuf)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                histBuf.position(0)
                com.nullsec.opticore.core.Native.histogram(histBuf, histW, histH, histBins)
                val copy = histBins.copyOf()
                val skin = skinRatioOf(histBuf, histW, histH)
                post { listener?.onHistogram(copy); listener?.onScene(skin) }
            }
        }

        /** 同一套调色再画一遍到录像面。 */
        private fun teeFrame(st: SurfaceTexture) {
            val egl = recEgl ?: return
            if (recW <= 0 || recH <= 0) return
            runCatching {
                val dpy = EGL14.eglGetCurrentDisplay()
                val ctx = EGL14.eglGetCurrentContext()
                if (dpy == EGL14.EGL_NO_DISPLAY || ctx == EGL14.EGL_NO_CONTEXT) return
                val win = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
                if (!EGL14.eglMakeCurrent(dpy, egl, egl, ctx)) return
                drawScene(0, recW, recH)
                EGLExt.eglPresentationTimeANDROID(dpy, egl, st.timestamp)
                EGL14.eglSwapBuffers(dpy, egl)
                EGL14.eglMakeCurrent(dpy, win, win, ctx)
            }
        }

        /** 肤色像素占比：YCbCr 双阈值，用来判断画面主体是人还是物。 */
        private fun skinRatioOf(buf: ByteBuffer, w: Int, h: Int): Float {
            var hit = 0
            var i = 0
            val total = w * h
            val stride = 8   // 每两个像素取一个，够判定场景，CPU 少一半
            while (i < total * 4) {
                val r = buf.get(i).toInt() and 0xFF
                val g = buf.get(i + 1).toInt() and 0xFF
                val b = buf.get(i + 2).toInt() and 0xFF
                val y = 0.299 * r + 0.587 * g + 0.114 * b
                val cb = 128 - 0.168736 * r - 0.331264 * g + 0.5 * b
                val cr = 128 + 0.5 * r - 0.418688 * g - 0.081312 * b
                if (y > 45 && cb > 77 && cb < 127 && cr > 133 && cr < 173) hit++
                i += stride
            }
            val n = total * 4 / stride
            return if (n == 0) 0f else hit.toFloat() / n
        }

        private fun drawScene(target: Int, w: Int, h: Int) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target)
            GLES30.glViewport(0, 0, w, h)
            GLES30.glClearColor(0.04f, 0.04f, 0.04f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            if (program == 0) return

            GLES30.glUseProgram(program)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uTex"), 0)

            GLES30.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
            GLES30.glUniform1f(uExposure, exposure)
            GLES30.glUniform1f(uContrast, contrast)
            GLES30.glUniform1f(uSat, saturation)
            GLES30.glUniform1f(uTemp, temp)
            GLES30.glUniform1f(uClarity, clarity)
            GLES30.glUniform1f(uFalse, if (falseColor) 1f else 0f)
            GLES30.glUniform1f(uTint, tint)
            GLES30.glUniform2f(uTexel, 1f / size.width, 1f / size.height)
            GLES30.glUniform1f(uFlip, if (mirror) 1f else 0f)

            if (!simpleProgram) {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uLut"), 1)
                GLES30.glUniform1f(uLutOn, if (lutReady) 1f else 0f)
                GLES30.glUniform1f(uPeaking, if (peaking) 1f else 0f)
                GLES30.glUniform1f(uZebra, if (zebra) 1f else 0f)
                GLES30.glUniform1f(uZebraTh, zebraThreshold)
            }

            val rot = ((extraRot % 360) + 360) % 360
            val rad = Math.toRadians(rot.toDouble())
            val cs = Math.cos(rad).toFloat()
            val sn = Math.sin(rad).toFloat()
            GLES30.glUniformMatrix2fv(uRot, 1, false, floatArrayOf(cs, -sn, sn, cs), 0)
            GLES30.glUniform2f(uUvOffset, 0f, 0f)

            // SurfaceTexture 自带变换可能已经含 90°，按矩阵判定，否则比例会算错导致拉伸
            val hintRotated = kotlin.math.abs(texMatrix[1]) > 0.5f || kotlin.math.abs(texMatrix[4]) > 0.5f
            val swapped = hintRotated != (rot == 90 || rot == 270)
            val tw = if (swapped) size.height else size.width
            val th = if (swapped) size.width else size.height
            val viewAspect = w.toFloat() / h.toFloat()
            val texAspect = tw.toFloat() / th.toFloat()
            val k = if (texAspect > viewAspect) viewAspect / texAspect else texAspect / viewAspect
            val z = zoom.coerceIn(1f, 12f)
            val sx = if (texAspect > viewAspect) k / z else 1f / z
            val sy = if (texAspect > viewAspect) 1f / z else k / z
            GLES30.glUniform2f(uUvScale, sx, sy)

            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glDisableVertexAttribArray(0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        }

        private fun link(vertex: String, fragment: String, bindAttr: Boolean): Int {
            val vs = compile(GLES30.GL_VERTEX_SHADER, vertex)
            val fs = compile(GLES30.GL_FRAGMENT_SHADER, fragment)
            if (vs == 0 || fs == 0) return 0
            val p = GLES30.glCreateProgram()
            GLES30.glAttachShader(p, vs)
            GLES30.glAttachShader(p, fs)
            if (bindAttr) GLES20.glBindAttribLocation(p, 0, "aPos")
            GLES30.glLinkProgram(p)
            val ok = IntArray(1)
            GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) {
                report("链接失败: " + GLES30.glGetProgramInfoLog(p))
                return 0
            }
            return p
        }

        private fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                report("编译失败: " + GLES30.glGetShaderInfoLog(s))
                return 0
            }
            return s
        }
    }

    companion object {

        private const val VERTEX_SRC = """#version 300 es
layout(location=0) in vec2 aPos;
uniform mat4 uTexMatrix;
uniform mat2 uRot;
uniform vec2 uUvScale;
uniform vec2 uUvOffset;
out vec2 vUv;
void main(){
    vec2 uv0 = aPos * 0.5 + 0.5;
    vec4 t = uTexMatrix * vec4(uv0, 0.0, 1.0);
    vec2 p = uRot * (t.xy - 0.5);
    vUv = p * uUvScale + 0.5;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        private const val FRAGMENT_SRC = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform sampler3D uLut;
uniform float uExposure, uContrast, uSat, uTemp, uTint;
uniform float uPeaking, uZebra, uZebraTh, uLutOn;
uniform float uClarity;
uniform float uFalse;
uniform vec2 uTexel;
uniform float uFlip;
in vec2 vUv;
out vec4 fragColor;
float luma(vec3 c){ return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
void main(){
    vec2 uv = vUv;
    if (uFlip > 0.5) uv.x = 1.0 - uv.x;
    vec3 c = texture(uTex, uv).rgb * uExposure;
    c = (c - 0.5) * (1.0 + uContrast) + 0.5;
    float y = luma(c);
    c = mix(vec3(y), c, uSat);
    c.r *= 1.0 + 0.15 * uTemp;
    c.b *= 1.0 - 0.15 * uTemp;
    c.g *= 1.0 + 0.10 * uTint;
    // 局部对比：拿邻域四点的亮度做低频，只在真边缘上补高频，色度不动，所以不会出彩边
    if (uClarity > 0.001) {
        float l0 = luma(c);
        float lo = (luma(texture(uTex, uv + vec2(uTexel.x, 0.0)).rgb)
                  + luma(texture(uTex, uv - vec2(uTexel.x, 0.0)).rgb)
                  + luma(texture(uTex, uv + vec2(0.0, uTexel.y)).rgb)
                  + luma(texture(uTex, uv - vec2(0.0, uTexel.y)).rgb)) * 0.25;
        float hp = l0 - lo;
        float w = smoothstep(0.015, 0.18, abs(hp));
        float add = hp * w * uClarity * 2.2 * (1.0 - clamp(l0, 0.0, 1.0));
        c += vec3(add);
    }
    c = clamp(c, 0.0, 1.0);
    if (uLutOn > 0.5) c = texture(uLut, c).rgb;
    // 假色：按亮度分区上色，用来判断曝光落点（18% 灰 = 绿）
    if (uFalse > 0.5) {
        float L = luma(c);
        if (L < 0.05) c = vec3(0.35, 0.0, 0.55);
        else if (L < 0.18) c = vec3(0.10, 0.25, 0.90);
        else if (L < 0.42) c = vec3(0.10, 0.75, 0.25);
        else if (L < 0.62) c = vec3(0.55);
        else if (L < 0.82) c = vec3(0.95, 0.85, 0.10);
        else if (L < 0.96) c = vec3(1.00, 0.55, 0.05);
        else c = vec3(1.00, 0.10, 0.10);
    }
    if (uPeaking > 0.5) {
        float gx = luma(texture(uTex, uv + vec2(uTexel.x, 0.0)).rgb)
                 - luma(texture(uTex, uv - vec2(uTexel.x, 0.0)).rgb);
        float gy = luma(texture(uTex, uv + vec2(0.0, uTexel.y)).rgb)
                 - luma(texture(uTex, uv - vec2(0.0, uTexel.y)).rgb);
        float g = sqrt(gx * gx + gy * gy);
        if (g > 0.06) c = mix(c, vec3(1.0, 0.12, 0.12), clamp((g - 0.06) * 7.0, 0.0, 1.0));
    }
    if (uZebra > 0.5 && luma(c) > uZebraTh) {
        float s = step(0.5, fract(gl_FragCoord.y * 0.125));
        c = mix(c, vec3(1.0), s * 0.9);
    }
    fragColor = vec4(c, 1.0);
}
"""

        private const val VERTEX_SIMPLE = """#version 100
attribute vec2 aPos;
uniform mat4 uTexMatrix;
uniform mat2 uRot;
uniform vec2 uUvScale;
varying vec2 vUv;
void main(){
    vec2 uv0 = aPos * 0.5 + 0.5;
    vec4 t = uTexMatrix * vec4(uv0, 0.0, 1.0);
    vec2 p = uRot * (t.xy - 0.5);
    vUv = p * uUvScale + 0.5;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        private const val FRAGMENT_SIMPLE = """#version 100
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform float uFlip;
varying vec2 vUv;
void main(){
    vec2 uv = vUv;
    if (uFlip > 0.5) uv.x = 1.0 - uv.x;
    gl_FragColor = vec4(texture2D(uTex, uv).rgb, 1.0);
}
"""
    }
}