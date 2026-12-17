package com.aquastudio.nowbarlyrics.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.aquastudio.nowbarlyrics.MainActivity
import com.aquastudio.nowbarlyrics.R
import com.aquastudio.nowbarlyrics.prefs.AppPrefs
import com.aquastudio.nowbarlyrics.state.LyricsStateBus
import com.aquastudio.nowbarlyrics.state.NowBarState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

class NowBarOverlayService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var prefs: AppPrefs
    private lateinit var windowManager: WindowManager

    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var ivAlbumArt: ImageView? = null
    private var tvLyricLine: TextView? = null
    private var tvSubLyric: TextView? = null
    private var progressMusic: ProgressBar? = null
    private var layoutControls: LinearLayout? = null
    private var tvTrackInfo: TextView? = null
    private var btnPlayPause: ImageButton? = null
    private var tvOffsetValue: TextView? = null

    private var isExpanded = false
    private var lastRenderedMain = ""
    private var lastRenderedSub = ""
    private var lastArtRef: Bitmap? = null
    private var autoHideJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = AppPrefs(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        startForegroundNotification()
        createOverlayIfPossible()
        observeState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REFRESH_STYLE -> {
                applyStylePrefs()
                applyVisibilityForOrientation()
            }
            else -> {
                if (overlayView == null) {
                    createOverlayIfPossible()
                }
                applyStylePrefs()
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyVisibilityForOrientation()
    }

    override fun onDestroy() {
        autoHideJob?.cancel()
        removeOverlay()
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundNotification() {
        val channelId = "aqua_now_bar_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "AquaNowBar 懸浮歌詞",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_stat_lyrics)
            .setContentTitle("AquaNowBar 動態島運行中")
            .setContentText("點擊開啟設定")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun createOverlayIfPossible() {
        if (!Settings.canDrawOverlays(this)) return
        if (overlayView != null) return

        val view = LayoutInflater.from(this).inflate(R.layout.view_now_bar, null)
        overlayView = view

        ivAlbumArt = view.findViewById(R.id.ivAlbumArt)
        tvLyricLine = view.findViewById(R.id.tvLyricLine)
        tvSubLyric = view.findViewById(R.id.tvSubLyric)
        progressMusic = view.findViewById(R.id.progressMusic)
        layoutControls = view.findViewById(R.id.layoutControls)
        tvTrackInfo = view.findViewById(R.id.tvTrackInfo)
        btnPlayPause = view.findViewById(R.id.btnPlayPause)
        tvOffsetValue = view.findViewById(R.id.tvOffsetValue)

        tvLyricLine?.isSelected = true
        tvSubLyric?.isSelected = true

        ivAlbumArt?.apply {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, outline: Outline) {
                    outline.setOval(0, 0, v.width, v.height)
                }
            }
        }

        view.findViewById<ImageButton>(R.id.btnPrev)?.setOnClickListener {
            LyricsStateBus.mediaControlHandler?.onPrevious()
        }
        btnPlayPause?.setOnClickListener {
            LyricsStateBus.mediaControlHandler?.onPlayPause()
        }
        view.findViewById<ImageButton>(R.id.btnNext)?.setOnClickListener {
            LyricsStateBus.mediaControlHandler?.onNext()
        }
        view.findViewById<TextView>(R.id.btnOffsetMinus)?.setOnClickListener {
            LyricsStateBus.mediaControlHandler?.onAdjustOffset(-500L)
        }
        view.findViewById<TextView>(R.id.btnOffsetPlus)?.setOnClickListener {
            LyricsStateBus.mediaControlHandler?.onAdjustOffset(500L)
        }
        tvOffsetValue?.setOnClickListener {
            LyricsStateBus.mediaControlHandler?.onResetOffset()
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = dpToPx(prefs.yOffsetDp)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        layoutParams = params

        setupTouchInteractions(view, params)
        view.visibility = View.GONE

        try {
            windowManager.addView(view, params)
            applyStylePrefs()
        } catch (_: Exception) {
            overlayView = null
        }
    }

    private fun setupTouchInteractions(view: View, params: WindowManager.LayoutParams) {
        var initialX = 0
        var initialY = 0
        var downX = 0f
        var downY = 0f
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    downX = event.rawX
                    downY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) {
                        moved = true
                        params.x = initialX + dx
                        params.y = (initialY + dy).coerceAtLeast(0)
                        try {
                            windowManager.updateViewLayout(view, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        isExpanded = !isExpanded
                        layoutControls?.visibility = if (isExpanded) View.VISIBLE else View.GONE
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun observeState() {
        scope.launch {
            LyricsStateBus.state.collectLatest { state ->
                renderState(state)
            }
        }
    }

    private fun renderState(state: NowBarState) {
        val view = overlayView ?: return
        if (!state.hasActiveMedia || state.displayText.isBlank()) {
            autoHideJob?.cancel()
            fadeOutAndHide(view)
            return
        }

        if (shouldHideForLandscape()) {
            view.visibility = View.GONE
            return
        }

        if (state.isPlaying || state.isPreview) {
            autoHideJob?.cancel()
            showWithFade(view)
        } else {
            showWithFade(view)
            autoHideJob?.cancel()
            autoHideJob = scope.launch {
                delay(5000L)
                if (!LyricsStateBus.state.value.isPlaying && !LyricsStateBus.state.value.isPreview) {
                    isExpanded = false
                    layoutControls?.visibility = View.GONE
                    fadeOutAndHide(view)
                }
            }
        }

        if (state.displayText != lastRenderedMain) {
            lastRenderedMain = state.displayText
            animateLyricText(tvLyricLine, state.displayText)
        }

        if (state.subText != lastRenderedSub) {
            lastRenderedSub = state.subText
            val subView = tvSubLyric
            if (subView != null) {
                if (state.subText.isBlank()) {
                    subView.visibility = View.GONE
                } else {
                    subView.visibility = View.VISIBLE
                    animateLyricText(subView, state.subText)
                }
            }
        }

        progressMusic?.progress = state.progressPermille

        if (state.albumArt !== lastArtRef) {
            lastArtRef = state.albumArt
            if (state.albumArt != null) {
                ivAlbumArt?.setImageBitmap(state.albumArt)
                val accent = extractAccentColor(state.albumArt)
                progressMusic?.progressTintList = ColorStateList.valueOf(accent)
            } else {
                ivAlbumArt?.setImageResource(R.drawable.ic_stat_lyrics)
                progressMusic?.progressTintList = ColorStateList.valueOf(0xFF4FC3F7.toInt())
            }
        }

        val trackLabel = when {
            state.title.isNotEmpty() && state.artist.isNotEmpty() -> "${state.title} · ${state.artist}"
            state.title.isNotEmpty() -> state.title
            else -> "AquaNowBar 動態島"
        }
        tvTrackInfo?.text = trackLabel

        btnPlayPause?.setImageResource(
            if (state.isPlaying) R.drawable.ic_pause else android.R.drawable.ic_media_play
        )

        val sec = state.offsetMs / 1000.0
        val sign = if (sec > 0) "+" else ""
        tvOffsetValue?.text = String.format("對拍 %s%.2fs", sign, sec)
    }

    private fun animateLyricText(tv: TextView?, newText: String) {
        if (tv == null) return
        tv.animate().cancel()
        tv.alpha = 0f
        tv.translationY = 6f
        tv.text = newText
        tv.isSelected = true
        tv.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(180L)
            .start()
    }

    private fun showWithFade(view: View) {
        val targetAlpha = (prefs.pillAlphaPercent / 100f).coerceIn(0.3f, 1f)
        if (view.visibility != View.VISIBLE) {
            view.alpha = 0f
            view.visibility = View.VISIBLE
            view.animate().alpha(targetAlpha).setDuration(200L).start()
        } else if (view.alpha < targetAlpha - 0.05f) {
            view.animate().alpha(targetAlpha).setDuration(150L).start()
        }
    }

    private fun fadeOutAndHide(view: View) {
        if (view.visibility != View.VISIBLE) return
        view.animate()
            .alpha(0f)
            .setDuration(220L)
            .withEndAction { view.visibility = View.GONE }
            .start()
    }

    private fun extractAccentColor(bitmap: Bitmap): Int {
        return try {
            val scaled = Bitmap.createScaledBitmap(bitmap, 8, 8, true)
            var rSum = 0L
            var gSum = 0L
            var bSum = 0L
            var count = 0L
            for (y in 0 until scaled.height) {
                for (x in 0 until scaled.width) {
                    val c = scaled.getPixel(x, y)
                    rSum += Color.red(c)
                    gSum += Color.green(c)
                    bSum += Color.blue(c)
                    count++
                }
            }
            if (count == 0L) return 0xFF4FC3F7.toInt()
            val hsv = FloatArray(3)
            Color.RGBToHSV(
                (rSum / count).toInt(),
                (gSum / count).toInt(),
                (bSum / count).toInt(),
                hsv
            )
            hsv[1] = hsv[1].coerceAtLeast(0.45f)
            hsv[2] = hsv[2].coerceAtLeast(0.75f)
            Color.HSVToColor(hsv)
        } catch (_: Exception) {
            0xFF4FC3F7.toInt()
        }
    }

    private fun applyStylePrefs() {
        val view = overlayView ?: return
        val params = layoutParams ?: return
        tvLyricLine?.textSize = prefs.fontSizeSp.toFloat()
        tvSubLyric?.textSize = (prefs.fontSizeSp - 2.5f).coerceAtLeast(9.5f)
        view.alpha = (prefs.pillAlphaPercent / 100f).coerceIn(0.3f, 1f)
        params.y = dpToPx(prefs.yOffsetDp)
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
    }

    private fun shouldHideForLandscape(): Boolean {
        return prefs.hideInLandscape &&
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    private fun applyVisibilityForOrientation() {
        val view = overlayView ?: return
        if (shouldHideForLandscape()) {
            view.visibility = View.GONE
        } else if (LyricsStateBus.state.value.hasActiveMedia) {
            showWithFade(view)
        }
    }

    private fun removeOverlay() {
        val view = overlayView ?: return
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {
        }
        overlayView = null
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }

    companion object {
        const val ACTION_STOP = "com.aquastudio.nowbarlyrics.ACTION_STOP"
        const val ACTION_REFRESH_STYLE = "com.aquastudio.nowbarlyrics.ACTION_REFRESH_STYLE"
        private const val NOTIF_ID = 1001
    }
}
