package com.aquastudio.nowbarlyrics

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.aquastudio.nowbarlyrics.prefs.AppPrefs
import com.aquastudio.nowbarlyrics.service.LyricsAccessibilityService
import com.aquastudio.nowbarlyrics.service.MediaMonitorService
import com.aquastudio.nowbarlyrics.service.NowBarOverlayService
import com.aquastudio.nowbarlyrics.state.LyricsStateBus
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: AppPrefs

    private lateinit var switchEnable: MaterialSwitch
    private lateinit var switchHideLandscape: MaterialSwitch
    private lateinit var tvOverlayStatus: TextView
    private lateinit var tvNotifAccessStatus: TextView
    private lateinit var tvAccessibilityStatus: TextView

    private val runtimePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        startNowBarService()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = AppPrefs(this)

        switchEnable = findViewById(R.id.switchEnableNowBar)
        switchHideLandscape = findViewById(R.id.switchHideLandscape)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        tvNotifAccessStatus = findViewById(R.id.tvNotifAccessStatus)
        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)

        setupPermissionButtons()
        setupControls()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
    }

    private fun setupPermissionButtons() {
        findViewById<MaterialButton>(R.id.btnOverlayPerm).setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        findViewById<MaterialButton>(R.id.btnNotifAccessPerm).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        findViewById<MaterialButton>(R.id.btnAccessibilityPerm).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<MaterialButton>(R.id.btnOpenAppInfo).setOnClickListener {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(intent)
        }
    }

    private fun setupControls() {
        switchEnable.isChecked = prefs.isEnabled
        switchHideLandscape.isChecked = prefs.hideInLandscape

        switchEnable.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                if (!Settings.canDrawOverlays(this)) {
                    switchEnable.isChecked = false
                    Toast.makeText(this, "請先開啟「懸浮視窗權限」", Toast.LENGTH_SHORT).show()
                    return@setOnCheckedChangeListener
                }
                prefs.isEnabled = true
                ensureRuntimePermissionsAndStart()
            } else {
                prefs.isEnabled = false
                stopNowBarService()
            }
        }

        switchHideLandscape.setOnCheckedChangeListener { _, isChecked ->
            prefs.hideInLandscape = isChecked
            notifyOverlayRefresh()
        }

        findViewById<MaterialButton>(R.id.btnPreviewDemo).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "請先開啟懸浮視窗權限", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!prefs.isEnabled) {
                prefs.isEnabled = true
                switchEnable.isChecked = true
            }
            ensureRuntimePermissionsAndStart()
            LyricsStateBus.update(
                text = "♪ 預覽歌詞：可拖曳位置，點擊展開控制列 ♪",
                isPlaying = true,
                hasActiveMedia = true,
                isPreview = true
            )
        }

        val tvYOffset = findViewById<TextView>(R.id.tvYOffsetLabel)
        val seekYOffset = findViewById<SeekBar>(R.id.seekYOffset)
        seekYOffset.progress = prefs.yOffsetDp
        tvYOffset.text = "垂直偏移（避開挖孔用）：${prefs.yOffsetDp} dp"
        seekYOffset.setOnSeekBarChangeListener(simpleSeekListener { value ->
            prefs.yOffsetDp = value
            tvYOffset.text = "垂直偏移（避開挖孔用）：$value dp"
            notifyOverlayRefresh()
        })

        val tvFontSize = findViewById<TextView>(R.id.tvFontSizeLabel)
        val seekFontSize = findViewById<SeekBar>(R.id.seekFontSize)
        seekFontSize.progress = (prefs.fontSizeSp - 10).coerceIn(0, 12)
        tvFontSize.text = "字體大小：${prefs.fontSizeSp} sp"
        seekFontSize.setOnSeekBarChangeListener(simpleSeekListener { value ->
            val sp = value + 10
            prefs.fontSizeSp = sp
            tvFontSize.text = "字體大小：$sp sp"
            notifyOverlayRefresh()
        })

        val tvAlpha = findViewById<TextView>(R.id.tvAlphaLabel)
        val seekAlpha = findViewById<SeekBar>(R.id.seekAlpha)
        seekAlpha.progress = (prefs.pillAlphaPercent - 30).coerceIn(0, 70)
        tvAlpha.text = "膠囊透明度：${prefs.pillAlphaPercent}%"
        seekAlpha.setOnSeekBarChangeListener(simpleSeekListener { value ->
            val alpha = value + 30
            prefs.pillAlphaPercent = alpha
            tvAlpha.text = "膠囊透明度：$alpha%"
            notifyOverlayRefresh()
        })
    }

    private fun refreshPermissionStatus() {
        val hasOverlay = Settings.canDrawOverlays(this)
        tvOverlayStatus.text = if (hasOverlay) "已授權 ✓" else "未授權（點擊右側開啟）"
        tvOverlayStatus.setTextColor(
            ContextCompat.getColor(this, if (hasOverlay) R.color.status_ok else R.color.status_warn)
        )

        val hasNotifAccess = isNotificationListenerEnabled()
        tvNotifAccessStatus.text = if (hasNotifAccess) "已授權 ✓" else "未授權（主力歌詞必開）"
        tvNotifAccessStatus.setTextColor(
            ContextCompat.getColor(this, if (hasNotifAccess) R.color.status_ok else R.color.status_warn)
        )

        val hasAccessibility = isAccessibilityEnabled()
        tvAccessibilityStatus.text = if (hasAccessibility) "已開啟 ✓" else "未開啟（YT Music 原生歌詞必開）"
        tvAccessibilityStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (hasAccessibility) R.color.status_ok else R.color.aqua_text_secondary
            )
        )
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
            .orEmpty()
        val flat = ComponentName(this, MediaMonitorService::class.java).flattenToString()
        return enabled.contains(flat)
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        val flat = ComponentName(this, LyricsAccessibilityService::class.java).flattenToString()
        return enabled.contains(flat)
    }

    private fun ensureRuntimePermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }

        if (needed.isNotEmpty()) {
            runtimePermLauncher.launch(needed.toTypedArray())
        } else {
            startNowBarService()
        }
    }

    private fun startNowBarService() {
        val intent = Intent(this, NowBarOverlayService::class.java)
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopNowBarService() {
        val intent = Intent(this, NowBarOverlayService::class.java).apply {
            action = NowBarOverlayService.ACTION_STOP
        }
        startService(intent)
    }

    private fun notifyOverlayRefresh() {
        if (!prefs.isEnabled) return
        val intent = Intent(this, NowBarOverlayService::class.java).apply {
            action = NowBarOverlayService.ACTION_REFRESH_STYLE
        }
        startService(intent)
    }

    private fun simpleSeekListener(onChange: (Int) -> Unit): SeekBar.OnSeekBarChangeListener {
        return object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onChange(progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }
    }
}
