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
        /**
         * 场景统计，用于自动档判断"拍的是什么"。
         * 四个量都在取景那一帧的直方图缓冲上算，与测光同一块区域，不额外读像素。
         */
        data class Scene(
            val skin: Float,      // 肤色像素占比
            val meanL: Float,     // 平均亮度 0..1
            val stdL: Float,      // 亮度标准差，低=平光
            val sat: Float,       // 平均饱和度 0..1
            val blueBias: Float   // 蓝多于红多少（−1..1），阴雨天为正
        )

        fun onScene(skinRatio: Float)
        /** 带完整统计的版本；旧实现可以只覆写上一个。 */
        fun onSceneFull(scene: Scene) {}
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
    /** 电子防抖位移（UV 单位），由 Activity 的陀螺仪积分写进来 */
    @Volatile var eisX = 0f
    @Volatile var eisY = 0f
    @Volatile var tint = 0f
    @Volatile var peaking = false
    @Volatile var zebra = false
    @Volatile var falseColor = false

    /** 人像：磨皮强度 0..1 */
    @Volatile var beauty = 0f
    @Volatile var sharp = 0f
    @Volatile var haze = 0f

    /**
     * 取景画幅（宽/高）。0 = 铺满整屏。
     * 传 9:16 这类值时，GL 只在屏幕中间那块矩形里出画面，两侧留黑边，
     * 取景框看到的就是成片会裁出来的那一块。
     */
    @Volatile var frameAspect = 0f

    /** 录像面自己的裁切比例（已换算到编码帧方向）。0 = 不裁。 */
    @Volatile var recFrameAspect = 0f
        set(v) { field = v; queueEvent { renderer.recFrameAspect = v } }
    /** 人像：肤色暖度 −1..1 */
    @Volatile var skinWarm = 0f
    /** 人像：高光柔光 0..1 */
    @Volatile var softGlow = 0f
    /** 暗角 0..1 */
    @Volatile var vignette = 0f
    /** 人像背景虚化强度 0..1（单摄分层近似） */
    @Volatile var bokeh = 0f
    /** 实时色度降噪 0..1，取景与录像同时生效 */
    @Volatile var denoise = 0f
    @Volatile var zebraThreshold = 0.92f
    @Volatile var mirror = false
    /** 与相机裁剪倍率一致的预览放大。 */
    @Volatile var zoom = 1f
    /** 相对 SurfaceTexture 自带变换的额外旋转，用于横屏补偿。 */
    @Volatile var extraRot = 0

    fun setLut(lut: FloatArray?) {
        lastLut = lut
        queueEvent { renderer.uploadLut(lut) }
    }

    @Volatile private var lastLut: FloatArray? = null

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
        private var uBeauty = -1
        private var uSkinWarm = -1
        private var uSoft = -1
        private var uVig = -1
        private var uBokeh = -1
        private var uDenoise = -1
        private var uSharp = -1
        private var uHaze = -1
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

        // 录像面里该按什么比例裁（已经是"编码帧方向"的比例，方向换算在 Controller 做完）。
        // 0 表示不裁。录像尺寸选得对时它就是编码帧自己的比例，剩不下黑边。
        @Volatile var recFrameAspect = 0f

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
            // 关键：不能在这里清 LUT。启动顺序是 boot() 先设预设、GL 面后创建，
            // 之前这里一句 uploadLut(null) 把滤镜全清了，看起来就是"滤镜没实现"。
            uploadLut(lastLut)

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
            uBeauty = GLES30.glGetUniformLocation(program, "uBeauty")
            uSkinWarm = GLES30.glGetUniformLocation(program, "uSkinWarm")
            uSoft = GLES30.glGetUniformLocation(program, "uSoft")
            uVig = GLES30.glGetUniformLocation(program, "uVig")
            uBokeh = GLES30.glGetUniformLocation(program, "uBokeh")
            uDenoise = GLES30.glGetUniformLocation(program, "uDenoise")
            uSharp = GLES30.glGetUniformLocation(program, "uSharp")
            uHaze = GLES30.glGetUniformLocation(program, "uHaze")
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

            drawScene(0, width, height, if (frameAspect > 0.01f) frameAspect else 0f)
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
                // 直方图与测光只看画幅里那一条，画幅外的黑边不算——否则 9:16 下
                // 一整列 0 会把直方图钉在最左边，测光也被黑边带偏。
                val a = if (frameAspect > 0.01f) frameAspect else histW.toFloat() / histH
                var rx = 0; var ry = 0; var rw = histW; var rh = histH
                val fa = histW.toFloat() / histH.toFloat()
                if (fa > a + 0.005f) {
                    rw = (histH * a).toInt().coerceAtLeast(2)
                    rx = (histW - rw) / 2
                } else if (fa < a - 0.005f) {
                    rh = (histW / a).toInt().coerceAtLeast(2)
                    ry = (histH - rh) / 2
                }
                com.nullsec.opticore.core.Native.histogramRect(histBuf, histW, histH, rx, ry, rw, rh, histBins)
                val copy = histBins.copyOf()
                val skin = skinRatioOf(histBuf, histW, histH, rx, ry, rw, rh)
                val scene = sceneStatsOf(histBuf, histW, rx, ry, rw, rh, skin)
                post {
                    listener?.onHistogram(copy)
                    listener?.onScene(skin)
                    scene?.let { listener?.onSceneFull(it) }
                }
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
                drawScene(0, recW, recH, recFrameAspect, 0f)
                EGLExt.eglPresentationTimeANDROID(dpy, egl, st.timestamp)
                EGL14.eglSwapBuffers(dpy, egl)
                EGL14.eglMakeCurrent(dpy, win, win, ctx)
            }
        }

        /**
         * 场景统计：平均亮度、亮度标准差、平均饱和度、蓝偏。
         * 与肤色扫描共用同一次遍历的步长（8 像素一取），只多三次累加。
         * 用 Rec.709 亮度与 HSV 近似饱和度，够判定"平光/高反差/灰蓝/彩度高低"。
         */
        private fun sceneStatsOf(
            buf: ByteBuffer, w: Int, rx: Int, ry: Int, rw: Int, rh: Int, skin: Float
        ): Listener.Scene {
            var sl = 0.0
            var sl2 = 0.0
            var ssat = 0.0
            var sbias = 0.0
            var n = 0
            val stride = 8
            for (y in ry until ry + rh) {
                var i = (y * w + rx) * 4
                for (x in 0 until rw) {
                    val r = buf.get(i).toInt() and 0xFF
                    val g = buf.get(i + 1).toInt() and 0xFF
                    val b = buf.get(i + 2).toInt() and 0xFF
                    val l = (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0
                    val mx = maxOf(r, g, b)
                    val mn = minOf(r, g, b)
                    val sat = if (mx == 0) 0.0 else (mx - mn).toDouble() / mx
                    sl += l; sl2 += l * l; ssat += sat
                    sbias += (b - r) / 255.0
                    n++
                    i += stride
                    if (n % rw == 0) break
                }
            }
            if (n <= 0) return Listener.Scene(skin, 0.5f, 0.2f, 0.2f, 0f)
            val mean = sl / n
            val varL = (sl2 / n - mean * mean).coerceAtLeast(0.0)
            return Listener.Scene(
                skin, mean.toFloat(), Math.sqrt(varL).toFloat(),
                (ssat / n).toFloat(), (sbias / n).toFloat()
            )
        }

        /** 肤色像素占比：YCbCr 双阈值，用来判断画面主体是人还是物。 */
        private fun skinRatioOf(
            buf: ByteBuffer, w: Int, h: Int,
            rx: Int, ry: Int, rw: Int, rh: Int
        ): Float {
            var hit = 0
            var seen = 0
            val stride = 8   // 每两个像素取一个，够判定场景，CPU 少一半
            for (y in ry until ry + rh) {
                var i = (y * w + rx) * 4
                for (x in 0 until rw) {
                    val r = buf.get(i).toInt() and 0xFF
                    val g = buf.get(i + 1).toInt() and 0xFF
                    val b = buf.get(i + 2).toInt() and 0xFF
                    val l = 0.299 * r + 0.587 * g + 0.114 * b
                    val cb = 128 - 0.168736 * r - 0.331264 * g + 0.5 * b
                    val cr = 128 + 0.5 * r - 0.418688 * g - 0.081312 * b
                    if (l > 45 && cb > 77 && cb < 127 && cr > 133 && cr < 173) hit++
                    seen++
                    i += stride
                    if (seen >= rw) break
                }
            }
            return if (seen == 0) 0f else hit.toFloat() / seen
        }

        private fun drawScene(target: Int, w: Int, h: Int, aspect: Float = 0f, clear: Float = 0.04f) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target)
            GLES30.glViewport(0, 0, w, h)
            GLES30.glClearColor(clear, clear, clear, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            if (program == 0) return

            // 画幅裁剪：把渲染限制在中间那块矩形里，其余区域保持清屏色。
            // 注意 uvScale 必须用这块矩形的宽高比来算，否则画面会被拉伸。
            var vx = 0
            var vy = 0
            var vw = w
            var vh = h
            if (aspect > 0.01f) {
                val wAspect = w.toFloat() / h.toFloat()
                if (wAspect > aspect) {
                    vw = (h * aspect).toInt().coerceAtLeast(1)
                    vx = (w - vw) / 2
                } else {
                    vh = (w / aspect).toInt().coerceAtLeast(1)
                    vy = (h - vh) / 2
                }
                GLES30.glViewport(vx, vy, vw, vh)
            }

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
            GLES30.glUniform1f(uBeauty, beauty)
            GLES30.glUniform1f(uSkinWarm, skinWarm)
            GLES30.glUniform1f(uSoft, softGlow)
            GLES30.glUniform1f(uVig, vignette)
            GLES30.glUniform1f(uBokeh, bokeh)
            GLES30.glUniform1f(uDenoise, denoise)
            GLES30.glUniform1f(uSharp, sharp)
            GLES30.glUniform1f(uHaze, haze)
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
            GLES30.glUniform2f(uUvOffset, eisX, eisY)

            // SurfaceTexture 自带变换可能已经含 90°，按矩阵判定，否则比例会算错导致拉伸
            val hintRotated = kotlin.math.abs(texMatrix[1]) > 0.5f || kotlin.math.abs(texMatrix[4]) > 0.5f
            val swapped = hintRotated != (rot == 90 || rot == 270)
            val tw = if (swapped) size.height else size.width
            val th = if (swapped) size.width else size.height
            val viewAspect = vw.toFloat() / vh.toFloat()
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
// 与成片同一条胶片曲线的取景版：sRGB 解码 → ACES 拟合 → sRGB 编码。
// 直接写 pow 太贵（Mali-G57 上 720p 每帧要多算六次 pow），烘成 32 级查表又要
// 赌驱动对常量数组动态索引的实现，所以这里用拟合好的有理函数：
// 最大绝对误差 0.003（不到 0.8/255），分母在整个 [0,1] 上都为正。
//   f(x) = (a0 + a1·x + a2·x²) / (1 + b1·x + b2·x²)
float filmic(float x) {
    float t = clamp(x, 0.0, 1.0);
    float num = -0.001582 + t * (0.183761 + t * 2.988319);
    float den = 1.0 + t * (-0.932888 + t * 3.426582);
    return clamp(num / max(den, 1e-3), 0.0, 1.0);
}
void main(){
    vec2 uv0 = aPos * 0.5 + 0.5;
    vec4 t = uTexMatrix * vec4(uv0, 0.0, 1.0);
    vec2 p = uRot * (t.xy - 0.5);
    vUv = p * uUvScale + 0.5 + uUvOffset;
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
uniform float uBeauty, uSkinWarm, uSoft, uVig, uBokeh;
uniform float uDenoise;
uniform float uSharp;
uniform float uHaze;
uniform vec2 uTexel;
uniform float uFlip;
in vec2 vUv;
out vec4 fragColor;
float luma(vec3 c){ return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
// 线性化前的近似 YCbCr：只拿来算色度差，不参与最终取色
vec3 toYcc(vec3 c){
    float y = luma(c);
    return vec3(y, (c.b - y) / 1.8556, (c.r - y) / 1.5748);
}
vec3 fromYcc(vec3 v){
    float r = v.x + 1.5748 * v.z;
    float b = v.x + 1.8556 * v.y;
    float g = (v.x - 0.2126 * r - 0.0722 * b) / 0.7152;
    return vec3(r, g, b);
}
float skinMask(vec3 c){
    // 和 CPU 侧统计同口径：Cb/Cr 双阈值判肤色
    float y  = luma(c);
    float cb = -0.168736*c.r - 0.331264*c.g + 0.5*c.b + 0.5;
    float cr =  0.5*c.r - 0.418688*c.g - 0.081312*c.b + 0.5;
    return (y > 0.12 && cb > 0.29 && cb < 0.51 && cr > 0.51 && cr < 0.69) ? 1.0 : 0.0;
}
void main(){
    vec2 uv = vUv;
    if (uFlip > 0.5) uv.x = 1.0 - uv.x;
    vec3 raw = texture(uTex, uv).rgb;

    // 雾天：暗通道近似。大半径取五点每通道最小，再取三通道最小——
    // 有雾的位置三个通道一起抬高，清透的位置至少一个通道很低。
    if (uHaze > 0.001) {
        vec2 e = uTexel * 6.0;
        vec3 m0 = raw;
        vec3 m1 = texture(uTex, uv + vec2(e.x, 0.0)).rgb;
        vec3 m2 = texture(uTex, uv - vec2(e.x, 0.0)).rgb;
        vec3 m3 = texture(uTex, uv + vec2(0.0, e.y)).rgb;
        vec3 m4 = texture(uTex, uv - vec2(0.0, e.y)).rgb;
        vec3 mn = min(min(m0, m1), min(min(m2, m3), m4));
        float dark = min(min(mn.r, mn.g), mn.b);
        // 大气光不能写死 0.92：阴天、室内这类场景整幅都在 0.3~0.5，
        // 固定 A 会让 A*(1-t) 比画面本身还大，减完全成负数 —— 取景变全黑、只剩亮边。
        // 这里跟着局部暗通道自适应，并夹住范围。
        float A = clamp(dark * 1.35 + 0.10, 0.30, 0.88);
        float t = clamp(1.0 - 0.72 * uHaze * (dark / A), 0.45, 1.0);
        // 高光保护：亮度已经接近雾色的一带不再往里灌增益
        float lum0 = luma(raw);
        float hp = smoothstep(0.70 * A, A, lum0);
        t = mix(t, 1.0, hp);
        float a1 = A * (1.0 - t);
        vec3 dh = (raw - vec3(a1)) / t;
        // 保底：去雾只提对比，不许把像素压到接近 0，也不许放大超过 3 倍
        raw = clamp(dh, raw * 0.45, raw * 3.0 + 0.05);
    }

    // 实时色度抑制：四邻域平均只动 Cb/Cr，亮度原样，锐度不掉。
    // 亮度差大的邻居被 gate 压掉，彩色边缘不会被抹灰。
    if (uDenoise > 0.001) {
        vec3 c0 = toYcc(raw);
        vec2 e = uTexel * 1.4;
        vec3 s = toYcc(texture(uTex, uv + vec2( e.x, 0.0)).rgb)
               + toYcc(texture(uTex, uv + vec2(-e.x, 0.0)).rgb)
               + toYcc(texture(uTex, uv + vec2(0.0,  e.y)).rgb)
               + toYcc(texture(uTex, uv + vec2(0.0, -e.y)).rgb);
        s *= 0.25;
        float gate = 1.0 - smoothstep(0.06, 0.22, abs(c0.x - s.x));
        float k = clamp(uDenoise * gate, 0.0, 0.85);
        raw = fromYcc(vec3(c0.x, mix(c0.y, s.y, k), mix(c0.z, s.z, k)));
    }

    vec3 c = raw * uExposure;

    // 人像磨皮：邻域只借"低频"，高频（五官、发丝）整段保留，所以不会糊成塑料
    float beautyDelta = 0.0;
    float skin = 0.0;
    if (uBeauty > 0.001) {
        float yr = luma(c);
        // 细层跨一步，压毛孔级的中频
        vec2 e = uTexel * 1.7;
        float yf = (luma(texture(uTex, uv + vec2(e.x, 0.0)).rgb)
                  + luma(texture(uTex, uv - vec2(e.x, 0.0)).rgb)
                  + luma(texture(uTex, uv + vec2(0.0, e.y)).rgb)
                  + luma(texture(uTex, uv - vec2(0.0, e.y)).rgb)) * 0.25 * uExposure;
        // 粗层跨两倍多，压肤色块内部的不均匀
        vec2 g = uTexel * 3.8;
        float yg = (luma(texture(uTex, uv + vec2(g.x, 0.0)).rgb)
                  + luma(texture(uTex, uv - vec2(g.x, 0.0)).rgb)
                  + luma(texture(uTex, uv + vec2(0.0, g.y)).rgb)
                  + luma(texture(uTex, uv - vec2(0.0, g.y)).rgb)) * 0.25 * uExposure;
        // 落差大的是五官发丝，整段放行；只有小落差（皮肤）参与平均
        float gf = 1.0 - smoothstep(0.018, 0.105, abs(yr - yf));
        float gg = 1.0 - smoothstep(0.030, 0.160, abs(yr - yg));
        beautyDelta = ((yf - yr) * gf * 0.62 + (yg - yr) * gg * 0.38) * uBeauty;
    }

    c = (c - 0.5) * (1.0 + uContrast) + 0.5;
    float y = luma(c);
    c = mix(vec3(y), c, uSat);
    c.r *= 1.0 + 0.15 * uTemp;
    c.b *= 1.0 - 0.15 * uTemp;
    c.g *= 1.0 + 0.10 * uTint;

    if (uBeauty > 0.001) {
        skin = skinMask(c);
        c += vec3(beautyDelta) * skin;
        // 肤色单独走暖调，背景不动，避免整张泛黄
        c.r += 0.05 * uSkinWarm * skin;
        c.b -= 0.04 * uSkinWarm * skin;
        c *= 1.0 + 0.02 * skin * uBeauty;
    }

    // 实时色度降噪：只动 Cb/Cr，亮度原样保留，所以细节不会被糊掉。
    // 权重按亮度差给，彩色边缘（亮度差大）不参与平均。
    if (uDenoise > 0.001) {
        vec2 d = uTexel * 1.5;
        vec3 nb = c;
        nb += texture(uTex, uv + vec2(d.x, 0.0)).rgb;
        nb += texture(uTex, uv - vec2(d.x, 0.0)).rgb;
        nb += texture(uTex, uv + vec2(0.0, d.y)).rgb;
        nb += texture(uTex, uv - vec2(0.0, d.y)).rgb;
        nb *= 0.2;
        float yc = 0.299 * c.r + 0.587 * c.g + 0.114 * c.b;
        float yb = 0.299 * nb.r + 0.587 * nb.g + 0.114 * nb.b;
        float k = 1.0 - smoothstep(0.02, 0.16, abs(yc - yb));
        float amt = clamp(k * uDenoise, 0.0, 1.0);
        float cb = -0.168736 * c.r - 0.331264 * c.g + 0.5 * c.b;
        float cr = 0.5 * c.r - 0.418688 * c.g - 0.081312 * c.b;
        float cb2 = -0.168736 * nb.r - 0.331264 * nb.g + 0.5 * nb.b;
        float cr2 = 0.5 * nb.r - 0.418688 * nb.g - 0.081312 * nb.b;
        cb = mix(cb, cb2, amt);
        cr = mix(cr, cr2, amt);
        c = vec3(yc + 1.402 * cr, yc - 0.344136 * cb - 0.714136 * cr, yc + 1.772 * cb);
    }

    // 局部对比：只补真边缘，且按中间调加权，暗部与高光两端收着，抑制光晕
    if (uClarity > 0.001) {
        float l0 = luma(c);
        float lo = (luma(texture(uTex, uv + vec2(uTexel.x, 0.0)).rgb)
                  + luma(texture(uTex, uv - vec2(uTexel.x, 0.0)).rgb)
                  + luma(texture(uTex, uv + vec2(0.0, uTexel.y)).rgb)
                  + luma(texture(uTex, uv - vec2(0.0, uTexel.y)).rgb)) * 0.25;
        float hp = l0 - lo;
        float w = smoothstep(0.02, 0.20, abs(hp));
        float mid = 1.0 - abs(l0 * 2.0 - 1.0);
        float add = clamp(hp * w * uClarity * 1.6, -0.05, 0.05) * (0.35 + 0.65 * mid);
        c += vec3(add);
    }

    // 单摄分层虚化：非肤色区按圆盘采样糊开，肤色区保持原样。
    // 没有深度图，靠肤色掩膜近似，边缘会有破绽，所以做成可调强度。
    // 模糊要走和主体同一套调色，否则开了 LUT / 降饱和后背景颜色对不上。
    if (uBokeh > 0.001) {
        float sk = skinMask(c);
        vec2 r = uTexel * (2.0 + 9.0 * uBokeh);
        vec3 bs = raw;
        bs += texture(uTex, uv + vec2( r.x,  0.0)).rgb;
        bs += texture(uTex, uv + vec2(-r.x,  0.0)).rgb;
        bs += texture(uTex, uv + vec2( 0.0,  r.y)).rgb;
        bs += texture(uTex, uv + vec2( 0.0, -r.y)).rgb;
        bs += texture(uTex, uv + vec2( r.x * 0.7,  r.y * 0.7)).rgb;
        bs += texture(uTex, uv + vec2(-r.x * 0.7,  r.y * 0.7)).rgb;
        bs += texture(uTex, uv + vec2( r.x * 0.7, -r.y * 0.7)).rgb;
        bs += texture(uTex, uv + vec2(-r.x * 0.7, -r.y * 0.7)).rgb;
        vec3 bl = bs * 0.1111 * uExposure;
        bl = (bl - 0.5) * (1.0 + uContrast) + 0.5;
        float yb = luma(bl);
        bl = mix(vec3(yb), bl, uSat);
        bl.r *= 1.0 + 0.15 * uTemp;
        bl.b *= 1.0 - 0.15 * uTemp;
        bl.g *= 1.0 + 0.10 * uTint;
        float w = (1.0 - sk) * uBokeh;
        c = mix(c, bl, clamp(w, 0.0, 0.92));
    }

    // 取景轻锐化：前置镜头本身偏软，加上预览放大，画面看着是糊的。
    // 只补中高频，且要求落差超过噪声门限才加——不然暗部会被推出颗粒感。
    if (uSharp > 0.001) {
        vec3 n = (texture(uTex, uv + vec2(uTexel.x, 0.0)).rgb
                + texture(uTex, uv - vec2(uTexel.x, 0.0)).rgb
                + texture(uTex, uv + vec2(0.0, uTexel.y)).rgb
                + texture(uTex, uv - vec2(0.0, uTexel.y)).rgb) * 0.25 * uExposure;
        float d = luma(c) - luma(n);
        float gate = smoothstep(0.004, 0.042, abs(d));
        c += vec3(clamp(d * gate * uSharp * 1.6, -0.06, 0.06));
    }

    // 胶片曲线：取景以前只做了一段高光肩部，中间调是"平"的，成片却走了 ACES，
    // 于是取景看到的和拍到的永远差一截。这里把成片那条曲线搬进来，
    // 每通道各走一次，取景与成片的明暗关系就真的一致了。
    c = vec3(filmic(c.r), filmic(c.g), filmic(c.b));

    if (uSoft > 0.001) {
        c += uSoft * smoothstep(0.72, 1.0, luma(c)) * 0.12;
    }
    if (uVig > 0.001) {
        float r = distance(uv, vec2(0.5));
        c *= 1.0 - uVig * smoothstep(0.42, 0.95, r) * 0.85;
    }

    c = clamp(c, 0.0, 1.0);
    if (uLutOn > 0.5) c = texture(uLut, c).rgb;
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
        float sz = step(0.5, fract(gl_FragCoord.y * 0.125));
        c = mix(c, vec3(1.0), sz * 0.9);
    }
    fragColor = vec4(c, 1.0);
}
"""

        private const val VERTEX_SIMPLE = """#version 100
attribute vec2 aPos;
uniform mat4 uTexMatrix;
uniform mat2 uRot;
uniform vec2 uUvScale;
uniform vec2 uUvOffset;
varying vec2 vUv;
void main(){
    vec2 uv0 = aPos * 0.5 + 0.5;
    vec4 t = uTexMatrix * vec4(uv0, 0.0, 1.0);
    vec2 p = uRot * (t.xy - 0.5);
    vUv = p * uUvScale + 0.5 + uUvOffset;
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