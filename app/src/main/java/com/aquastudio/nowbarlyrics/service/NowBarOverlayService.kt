package com.aquastudio.nowbarlyrics.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Outline
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.aquastudio.nowbarlyrics.MainActivity
import com.aquastudio.nowbarlyrics.R
import com.aquastudio.nowbarlyrics.prefs.AppPrefs
import com.aquastudio.nowbarlyrics.state.LyricsStateBus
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
    private lateinit var windowManager: WindowManager
    private lateinit var prefs: AppPrefs

    private var overlayView: ViewGroup? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var ivAlbumArt: ImageView? = null
    private var tvLyric: TextView? = null
    private var tvTrackInfo: TextView? = null
    private var layoutControls: LinearLayout? = null
    private var btnPlayPause: ImageButton? = null

    private var safeCutoutTopPx: Int = 0
    private var isExpanded = false
    private var lastDisplayedText = ""
    private var autoCollapseJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = AppPrefs(this)
        try {
            startAsForeground()
        } catch (e: Throwable) {
            showError("前景服務失敗", e)
            stopSelf()
            return
        }
        attachOverlayIfAllowed()
        observeLyricsState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_REFRESH_STYLE -> applyVisualPreferences()
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateVisibilityForOrientation(newConfig.orientation)
    }

    override fun onDestroy() {
        autoCollapseJob?.cancel()
        scope.cancel()
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        overlayView = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun showError(stage: String, e: Throwable) {
        val msg = "$stage: ${e.javaClass.simpleName} - ${e.message}"
        Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
    }

    private fun startAsForeground() {
        val channelId = "aqua_nowbar_service"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "AquaNowBar 懸浮歌詞服務",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }

        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_stat_lyrics)
            .setContentTitle("AquaNowBarLyrics 執行中")
            .setContentText("點擊開啟設定或調整位置")
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun attachOverlayIfAllowed() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(applicationContext, "尚未開啟懸浮視窗權限", Toast.LENGTH_SHORT).show()
            stopSelf()
            return
        }

        try {
            val themedContext = ContextThemeWrapper(this, R.style.Theme_AquaNowBar)
            val view = LayoutInflater.from(themedContext).inflate(R.layout.view_now_bar, null) as ViewGroup
            overlayView = view
            ivAlbumArt = view.findViewById(R.id.ivAlbumArt)
            tvLyric = view.findViewById(R.id.tvLyricLine)
            tvTrackInfo = view.findViewById(R.id.tvTrackInfo)
            layoutControls = view.findViewById(R.id.layoutControls)
            btnPlayPause = view.findViewById(R.id.btnPlayPause)

            tvLyric?.isSelected = true

            ivAlbumArt?.apply {
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: Outline) {
                        outline.setRoundRect(0, 0, v.width, v.height, dpToPx(6).toFloat())
                    }
                }
            }

            view.findViewById<ImageButton>(R.id.btnPrev).setOnClickListener {
                LyricsStateBus.mediaControlHandler?.onPrevious()
                scheduleAutoCollapse()
            }
            view.findViewById<ImageButton>(R.id.btnNext).setOnClickListener {
                LyricsStateBus.mediaControlHandler?.onNext()
                scheduleAutoCollapse()
            }
            btnPlayPause?.setOnClickListener {
                LyricsStateBus.mediaControlHandler?.onPlayPause()
                scheduleAutoCollapse()
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dpToPx(prefs.yOffsetDp)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            layoutParams = params

            view.setOnApplyWindowInsetsListener { _, insets ->
                val cutoutTop = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    insets.displayCutout?.safeInsetTop ?: 0
                } else {
                    0
                }
                if (cutoutTop != safeCutoutTopPx) {
                    safeCutoutTopPx = cutoutTop
                    applyVisualPreferences()
                }
                insets
            }

            setupTouchAndDrag(view, params)
            windowManager.addView(view, params)
            applyVisualPreferences()
            updateVisibilityForOrientation(resources.configuration.orientation)
        } catch (e: Throwable) {
            showError("懸浮視窗失敗", e)
            stopSelf()
        }
    }

    private fun setExpanded(expand: Boolean) {
        if (isExpanded == expand) return
        isExpanded = expand
        overlayView?.let { root ->
            val transition = AutoTransition().apply { duration = 200L }
            TransitionManager.beginDelayedTransition(root, transition)
        }
        layoutControls?.visibility = if (expand) View.VISIBLE else View.GONE
        if (expand) {
            scheduleAutoCollapse()
        } else {
            autoCollapseJob?.cancel()
        }
    }

    private fun scheduleAutoCollapse() {
        autoCollapseJob?.cancel()
        autoCollapseJob = scope.launch {
            delay(4000L)
            setExpanded(false)
        }
    }

    private fun setupTouchAndDrag(view: View, params: WindowManager.LayoutParams) {
        var initialX = 0
        var initialY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var isDragging = false

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        isDragging = true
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
                    if (!isDragging) {
                        setExpanded(!isExpanded)
                    } else {
                        val newOffsetPx = (params.y - safeCutoutTopPx).coerceAtLeast(0)
                        prefs.yOffsetDp = pxToDp(newOffsetPx).coerceIn(0, 120)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun observeLyricsState() {
        scope.launch {
            LyricsStateBus.state.collectLatest { state ->
                val view = overlayView ?: return@collectLatest
                if (!state.hasActiveMedia || state.displayText.isBlank()) {
                    view.visibility = View.GONE
                    return@collectLatest
                }

                val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                if (prefs.hideInLandscape && isLandscape) {
                    view.visibility = View.GONE
                    return@collectLatest
                }

                view.visibility = View.VISIBLE

                if (state.displayText != lastDisplayedText) {
                    lastDisplayedText = state.displayText
                    tvLyric?.animate()?.cancel()
                    tvLyric?.alpha = 0.25f
                    tvLyric?.text = state.displayText
                    tvLyric?.animate()?.alpha(1f)?.setDuration(180L)?.start()
                }

                if (state.albumArt != null) {
                    ivAlbumArt?.setImageBitmap(state.albumArt)
                } else {
                    ivAlbumArt?.setImageResource(R.drawable.ic_stat_lyrics)
                }

                val infoText = when {
                    state.title.isNotEmpty() && state.artist.isNotEmpty() -> "${state.title} · ${state.artist}"
                    state.title.isNotEmpty() -> state.title
                    else -> ""
                }
                tvTrackInfo?.text = infoText
                tvTrackInfo?.visibility = if (infoText.isNotEmpty()) View.VISIBLE else View.GONE

                btnPlayPause?.setImageResource(
                    if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
                )
            }
        }
    }

    private fun applyVisualPreferences() {
        val view = overlayView ?: return
        val params = layoutParams ?: return
        tvLyric?.setTextSize(TypedValue.COMPLEX_UNIT_SP, prefs.fontSizeSp.toFloat())
        view.alpha = (prefs.pillAlphaPercent.coerceIn(30, 100)) / 100f
        params.y = safeCutoutTopPx + dpToPx(prefs.yOffsetDp)
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
        updateVisibilityForOrientation(resources.configuration.orientation)
    }

    private fun updateVisibilityForOrientation(orientation: Int) {
        val view = overlayView ?: return
        val state = LyricsStateBus.state.value
        val hideNow = (prefs.hideInLandscape && orientation == Configuration.ORIENTATION_LANDSCAPE) ||
            !state.hasActiveMedia || state.displayText.isBlank()
        view.visibility = if (hideNow) View.GONE else View.VISIBLE
    }

    private fun dpToPx(dp: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun pxToDp(px: Int): Int {
        return (px / resources.displayMetrics.density).toInt()
    }

    companion object {
        const val NOTIFICATION_ID = 1008
        const val ACTION_REFRESH_STYLE = "com.aquastudio.nowbarlyrics.REFRESH_STYLE"
        const val ACTION_STOP = "com.aquastudio.nowbarlyrics.STOP"
    }
}
