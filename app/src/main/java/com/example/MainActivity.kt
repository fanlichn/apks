package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "gametest_agent_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_DEVICE_NAME = "device_name"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var screenCaptureManager: ScreenCaptureManager

    private val prefs by lazy {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, AgentService::class.java).apply {
                action = AgentService.ACTION_START_CAPTURE
                putExtra(AgentService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(AgentService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            AgentStateBus.log("[权限] 已授予屏幕录制权限")
        } else {
            Toast.makeText(this, R.string.error_capture_denied, Toast.LENGTH_SHORT).show()
            AgentStateBus.log("[权限] 屏幕录制权限被拒绝")
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            AgentStateBus.log("[权限] 通知权限未授予，前台服务状态栏通知可能不显示")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        screenCaptureManager = ScreenCaptureManager(applicationContext)

        setupWindowInsets()
        loadSavedConfig()
        bindInteractions()
        observeState()
        refreshPermissionCards()
        requestNotificationPermissionIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionCards()
    }

    private fun setupWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.mainScrollView.setPadding(
                systemBars.left,
                systemBars.top,
                systemBars.right,
                systemBars.bottom
            )
            insets
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun loadSavedConfig() {
        val defaultUrl = getString(R.string.default_server_url)
        val savedUrl = prefs.getString(KEY_SERVER_URL, defaultUrl) ?: defaultUrl
        val savedDevice = prefs.getString(KEY_DEVICE_NAME, Build.MODEL) ?: Build.MODEL

        binding.etServerUrl.setText(savedUrl)
        binding.etDeviceName.setText(savedDevice)

        val dims = screenCaptureManager.getScreenDimensions()
        binding.tvScreenResolution.text = getString(
            R.string.screen_resolution_format,
            dims.width,
            dims.height
        )
    }

    private fun saveConfig() {
        val url = binding.etServerUrl.text?.toString()?.trim().orEmpty()
        val device = binding.etDeviceName.text?.toString()?.trim().orEmpty().ifEmpty { Build.MODEL }
        prefs.edit()
            .putString(KEY_SERVER_URL, url)
            .putString(KEY_DEVICE_NAME, device)
            .apply()
    }

    @SuppressLint("BatteryLife")
    private fun bindInteractions() {
        binding.cardAccessibility.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) {
                AgentStateBus.log("[警告] 无法打开无障碍设置: ${e.message}")
            }
        }

        binding.cardOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            try {
                startActivity(intent)
            } catch (e: Exception) {
                AgentStateBus.log("[警告] 无法打开悬浮窗权限设置: ${e.message}")
            }
        }

        binding.cardScreenCapture.setOnClickListener {
            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
        }

        binding.cardBatteryOpt.setOnClickListener {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
                val requestIntent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
                try {
                    startActivity(requestIntent)
                    return@setOnClickListener
                } catch (_: Exception) {
                    // Fallback to system battery optimization list
                }
            }
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: Exception) {
                AgentStateBus.log("[警告] 无法打开电池优化设置: ${e.message}")
            }
        }

        binding.btnToggleConnect.setOnClickListener {
            val status = AgentStateBus.connectionStatus.value
            if (status == ConnectionStatus.CONNECTED ||
                status == ConnectionStatus.CONNECTING ||
                status == ConnectionStatus.RECONNECTING
            ) {
                val intent = Intent(this, AgentService::class.java).apply {
                    action = AgentService.ACTION_DISCONNECT
                }
                startService(intent)
            } else {
                val url = binding.etServerUrl.text?.toString()?.trim().orEmpty()
                if (!url.startsWith("ws://") && !url.startsWith("wss://")) {
                    Toast.makeText(this, R.string.error_empty_url, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                saveConfig()
                val deviceName = binding.etDeviceName.text?.toString()?.trim().orEmpty()
                    .ifEmpty { Build.MODEL }
                val intent = Intent(this, AgentService::class.java).apply {
                    action = AgentService.ACTION_CONNECT
                    putExtra(AgentService.EXTRA_SERVER_URL, url)
                    putExtra(AgentService.EXTRA_DEVICE_NAME, deviceName)
                }
                ContextCompat.startForegroundService(this, intent)
            }
        }

        binding.btnClearLogs.setOnClickListener {
            AgentStateBus.clearLogs()
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    AgentStateBus.connectionStatus.collect { status ->
                        renderConnectionStatus(status)
                    }
                }
                launch {
                    AgentStateBus.mediaProjectionReady.collect { ready ->
                        renderStatusPill(
                            view = binding.tvScreenCaptureStatus,
                            isPositive = ready
                        )
                    }
                }
                launch {
                    AgentStateBus.logs.collect { lines ->
                        binding.tvLogs.text = if (lines.isEmpty()) {
                            getString(R.string.logs_placeholder)
                        } else {
                            lines.joinToString("\n")
                        }
                        binding.scrollLogs.post {
                            binding.scrollLogs.fullScroll(View.FOCUS_DOWN)
                        }
                    }
                }
            }
        }
    }

    private fun refreshPermissionCards() {
        renderStatusPill(
            view = binding.tvAccessibilityStatus,
            isPositive = isAccessibilityServiceEnabled()
        )
        renderStatusPill(
            view = binding.tvOverlayStatus,
            isPositive = Settings.canDrawOverlays(this)
        )
        renderStatusPill(
            view = binding.tvScreenCaptureStatus,
            isPositive = AgentStateBus.mediaProjectionReady.value
        )
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        renderStatusPill(
            view = binding.tvBatteryStatus,
            isPositive = powerManager.isIgnoringBatteryOptimizations(packageName)
        )
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        if (AutoTestAccessibilityService.instance != null) return true
        val expectedFull = "$packageName/${AutoTestAccessibilityService::class.java.name}"
        val expectedShort = "$packageName/.${AutoTestAccessibilityService::class.java.simpleName}"
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
            val component = splitter.next()
            if (component.equals(expectedFull, ignoreCase = true) ||
                component.equals(expectedShort, ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    private fun renderStatusPill(view: TextView, isPositive: Boolean) {
        view.text = getString(if (isPositive) R.string.perm_enabled else R.string.perm_disabled)
        val bgColor = ContextCompat.getColor(
            this,
            if (isPositive) R.color.status_ok_bg else R.color.status_warn_bg
        )
        val textColor = ContextCompat.getColor(
            this,
            if (isPositive) R.color.status_ok_text else R.color.status_warn_text
        )
        view.backgroundTintList = android.content.res.ColorStateList.valueOf(bgColor)
        view.setTextColor(textColor)
    }

    private fun renderConnectionStatus(status: ConnectionStatus) {
        val (badgeText, bgRes, txtRes, btnText, btnColorRes) = when (status) {
            ConnectionStatus.DISCONNECTED -> Quintuple(
                getString(R.string.status_disconnected),
                R.color.status_error_bg,
                R.color.status_error_text,
                getString(R.string.btn_connect),
                R.color.brand_primary
            )
            ConnectionStatus.CONNECTING -> Quintuple(
                getString(R.string.status_connecting),
                R.color.status_warn_bg,
                R.color.status_warn_text,
                getString(R.string.btn_disconnect),
                R.color.status_error
            )
            ConnectionStatus.RECONNECTING -> Quintuple(
                getString(R.string.status_reconnecting),
                R.color.status_warn_bg,
                R.color.status_warn_text,
                getString(R.string.btn_disconnect),
                R.color.status_error
            )
            ConnectionStatus.CONNECTED -> Quintuple(
                getString(R.string.status_connected),
                R.color.status_ok_bg,
                R.color.status_ok_text,
                getString(R.string.btn_disconnect),
                R.color.status_error
            )
        }
        binding.tvConnectionBadge.text = badgeText
        binding.tvConnectionBadge.backgroundTintList =
            android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
        binding.tvConnectionBadge.setTextColor(ContextCompat.getColor(this, txtRes))
        binding.btnToggleConnect.text = btnText
        binding.btnToggleConnect.backgroundTintList =
            android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this, btnColorRes))
    }

    private data class Quintuple<A, B, C, D, E>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
        val fifth: E
    )
}
