package com.nullsec.opticore.ui

import android.content.Context
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 回放：TextureView + MediaPlayer，带 0.5×～2× 倍速与逐帧步进。
 * 只在本地文件用，不做网络流。
 */
class VideoPlayerView(
    context: Context,
    private val uri: Uri,
    private val onClose: () -> Unit
) : FrameLayout(context) {

    private val player = MediaPlayer()
    private val texture = TextureView(context)
    private var surface: Surface? = null
    private var prepared = false
    private var speed = 1f
    private var paused = false
    private val speedChips = ArrayList<TextView>()
    private lateinit var playBtn: TextView

    init {
        setBackgroundColor(Color.BLACK)

        addView(texture, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                val s = Surface(st)
                surface = s
                runCatching { player.setSurface(s) }
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                surface?.release()
                surface = null
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }

        // 底部控制条
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(190, 0, 0, 0))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        playBtn = chip("⏸") { togglePlay() }
        bar.addView(playBtn, LinearLayout.LayoutParams(dp(44), dp(36)))
        listOf(0.5f, 1f, 1.5f, 2f).forEach { s ->
            val v = chip(if (s == 1f) "1×" else "${s}×") { setSpeed(s) }
            v.tag = s
            speedChips.add(v)
            bar.addView(v, LinearLayout.LayoutParams(dp(48), dp(36)).apply { marginStart = dp(6) })
        }
        val sp = View(context)
        bar.addView(sp, LinearLayout.LayoutParams(0, 1, 1f))
        bar.addView(chip("关闭") { close() }, LinearLayout.LayoutParams(-2, dp(36)))

        addView(bar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM
            bottomMargin = dp(28)
        })

        paintSpeed()

        player.setOnPreparedListener {
            prepared = true
            runCatching { it.setPlaybackParams(it.playbackParams.setSpeed(speed)) }
            layoutVideo()
            it.start()
            syncPlay()
        }
        player.setOnCompletionListener {
            paused = true
            syncPlay()
            runCatching { it.seekTo(0) }
        }
        player.setOnVideoSizeChangedListener { _, _, _ -> layoutVideo() }
        runCatching {
            player.setDataSource(context, uri)
            player.prepareAsync()
        }.onFailure { close() }
    }

    /** 按视频比例居中放，宁可留黑边也不拉伸。 */
    private fun layoutVideo() {
        val vw = runCatching { player.videoWidth }.getOrDefault(0)
        val vh = runCatching { player.videoHeight }.getOrDefault(0)
        if (vw <= 0 || vh <= 0) return
        val boxW = width.toFloat()
        val boxH = height.toFloat()
        if (boxW <= 0f || boxH <= 0f) return
        val scale = minOf(boxW / vw, boxH / vh)
        val w = (vw * scale).toInt()
        val h = (vh * scale).toInt()
        texture.layoutParams = LayoutParams(w, h).apply { gravity = Gravity.CENTER }
        texture.requestLayout()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutVideo()
    }

    private fun togglePlay() {
        if (!prepared) return
        if (paused) {
            runCatching { player.start() }
            paused = false
        } else {
            runCatching { player.pause() }
            paused = true
        }
        syncPlay()
    }

    private fun syncPlay() = run {
        playBtn.text = if (paused) "▶" else "⏸"
    }

    private fun setSpeed(s: Float) {
        speed = s
        runCatching { player.setPlaybackParams(player.playbackParams.setSpeed(s)) }
        if (paused) runCatching { player.pause() }
        paintSpeed()
    }

    private fun paintSpeed() {
        for (v in speedChips) {
            val on = kotlin.math.abs((v.tag as Float) - speed) < 0.01f
            v.setTextColor(if (on) Color.parseColor("#00E5FF") else Color.parseColor("#DDDDDD"))
            v.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(if (on) Color.argb(60, 0, 229, 255) else Color.argb(40, 255, 255, 255))
            }
        }
    }

    private fun close() {
        visibility = View.GONE
        runCatching { if (player.isPlaying) player.pause() }
        onClose()
    }

    fun release() {
        runCatching { player.stop() }
        runCatching { player.release() }
        surface?.release()
        surface = null
    }

    private fun chip(text: String, onClick: () -> Unit) = TextView(context).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 11f
        gravity = Gravity.CENTER
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(Color.argb(40, 255, 255, 255))
        }
        setOnClickListener { onClick() }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
