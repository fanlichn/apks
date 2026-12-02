package com.example

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import kotlin.math.min

class AgentService : Service() {

    companion object {
        const val ACTION_CONNECT = "com.example.action.CONNECT"
        const val ACTION_DISCONNECT = "com.example.action.DISCONNECT"
        const val ACTION_START_CAPTURE = "com.example.action.START_CAPTURE"

        const val EXTRA_SERVER_URL = "extra_server_url"
        const val EXTRA_DEVICE_NAME = "extra_device_name"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "gametest_agent_channel"
        private const val HEARTBEAT_INTERVAL_MS = 15_000L
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson = Gson()

    private lateinit var screenCaptureManager: ScreenCaptureManager
    private lateinit var okHttpClient: OkHttpClient

    private var webSocket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null

    private var currentServerUrl: String = ""
    private var currentDeviceName: String = Build.MODEL
    private var manualDisconnect: Boolean = false
    private var reconnectAttempts: Int = 0
    private var mediaProjectionActive: Boolean = false

    override fun onCreate() {
        super.onCreate()
        screenCaptureManager = ScreenCaptureManager(applicationContext)
        okHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_CAPTURE -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE)
                val resultData = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
                if (resultCode != Int.MIN_VALUE && resultData != null) {
                    // Android 14 (API 34+): Upgrade startForeground with FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    // only AFTER receiving resultCode & resultData from MediaProjection consent.
                    mediaProjectionActive = true
                    promoteForeground(
                        statusText = getString(R.string.notification_text_ready),
                        withMediaProjection = true
                    )
                    try {
                        screenCaptureManager.start(resultCode, resultData)
                    } catch (e: Exception) {
                        mediaProjectionActive = false
                        AgentStateBus.setMediaProjectionReady(false)
                        promoteForeground(
                            statusText = getString(R.string.notification_text_ready),
                            withMediaProjection = false
                        )
                        AgentStateBus.log("[错误] 启动屏幕采集失败: ${e.message}")
                    }
                }
            }

            ACTION_CONNECT -> {
                val url = intent.getStringExtra(EXTRA_SERVER_URL)?.trim().orEmpty()
                val deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME)?.trim().orEmpty()
                if (url.isNotEmpty()) {
                    currentServerUrl = url
                    currentDeviceName = deviceName.ifEmpty { Build.MODEL }
                    manualDisconnect = false
                    reconnectAttempts = 0
                    // Start foreground with DATA_SYNC initially (or include MEDIA_PROJECTION only if already granted)
                    promoteForeground(
                        statusText = getString(R.string.notification_text_connecting),
                        withMediaProjection = mediaProjectionActive
                    )
                    connectWebSocket()
                }
            }

            ACTION_DISCONNECT -> {
                disconnectWebSocket()
                if (!mediaProjectionActive) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    promoteForeground(
                        statusText = getString(R.string.notification_text_ready),
                        withMediaProjection = true
                    )
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        manualDisconnect = true
        heartbeatJob?.cancel()
        reconnectJob?.cancel()
        webSocket?.close(1000, "Service destroyed")
        webSocket = null
        screenCaptureManager.stop()
        serviceScope.cancel()
        AgentStateBus.setConnectionStatus(ConnectionStatus.DISCONNECTED)
        super.onDestroy()
    }

    private fun promoteForeground(statusText: String, withMediaProjection: Boolean) {
        val notification = buildNotification(statusText)
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (withMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgType)
    }

    private fun connectWebSocket() {
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        webSocket?.cancel()
        webSocket = null

        val url = currentServerUrl
        if (url.isEmpty()) return

        AgentStateBus.setConnectionStatus(
            if (reconnectAttempts == 0) ConnectionStatus.CONNECTING else ConnectionStatus.RECONNECTING
        )
        AgentStateBus.log("[网络] 正在连接: $url")

        val request = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            AgentStateBus.log("[错误] 无效的 WebSocket 地址: ${e.message}")
            AgentStateBus.setConnectionStatus(ConnectionStatus.DISCONNECTED)
            return
        }

        webSocket = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                reconnectAttempts = 0
                AgentStateBus.setConnectionStatus(ConnectionStatus.CONNECTED)
                promoteForeground(
                    statusText = getString(R.string.notification_text_connected),
                    withMediaProjection = mediaProjectionActive
                )
                AgentStateBus.log("[网络] WebSocket 已连接")

                val dims = screenCaptureManager.getScreenDimensions()
                val registerJson = gson.toJson(
                    RegisterMessage(
                        deviceId = currentDeviceName,
                        screenW = dims.width,
                        screenH = dims.height
                    )
                )
                ws.send(registerJson)
                AgentStateBus.log("[发送] register (device_id=$currentDeviceName, ${dims.width}x${dims.height})")
                startHeartbeat(ws)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                serviceScope.launch {
                    handleIncomingMessage(ws, text)
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                heartbeatJob?.cancel()
                AgentStateBus.log("[网络] 连接已关闭 ($code: $reason)")
                handleDisconnect()
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                heartbeatJob?.cancel()
                AgentStateBus.log("[网络] 连接异常: ${t.message ?: t.javaClass.simpleName}")
                handleDisconnect()
            }
        })
    }

    private fun disconnectWebSocket() {
        manualDisconnect = true
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        webSocket?.close(1000, "User disconnected")
        webSocket = null
        AgentStateBus.setConnectionStatus(ConnectionStatus.DISCONNECTED)
        AgentStateBus.log("[网络] 已主动断开服务器连接")
    }

    private fun handleDisconnect() {
        webSocket = null
        if (manualDisconnect) {
            AgentStateBus.setConnectionStatus(ConnectionStatus.DISCONNECTED)
            return
        }
        AgentStateBus.setConnectionStatus(ConnectionStatus.RECONNECTING)
        reconnectJob?.cancel()
        reconnectJob = serviceScope.launch {
            val delayMs = (2000L * (1 shl min(reconnectAttempts, 4))).coerceAtMost(30_000L)
            reconnectAttempts++
            AgentStateBus.log("[网络] ${delayMs / 1000}秒后尝试第 $reconnectAttempts 次重连…")
            delay(delayMs)
            if (!manualDisconnect && currentServerUrl.isNotEmpty()) {
                connectWebSocket()
            }
        }
    }

    private fun startHeartbeat(ws: WebSocket) {
        heartbeatJob?.cancel()
        heartbeatJob = serviceScope.launch {
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_MS)
                val sent = ws.send(gson.toJson(PingMessage()))
                if (!sent) {
                    AgentStateBus.log("[心跳] 发送失败，等待连接恢复")
                    break
                }
            }
        }
    }

    private suspend fun handleIncomingMessage(ws: WebSocket, rawText: String) {
        val cmd = try {
            gson.fromJson(rawText, ServerCommand::class.java)
        } catch (e: Exception) {
            AgentStateBus.log("[错误] JSON 解析失败: ${e.message}")
            return
        }

        val type = cmd?.type ?: return
        val reqId = cmd.reqId.orEmpty()
        AgentStateBus.log("[指令] 收到 $type (req_id=$reqId)")

        when (type) {
            "list_apps" -> {
                val apps = queryLaunchableApps()
                val res = ListAppsResponse(reqId = reqId, apps = apps)
                ws.send(gson.toJson(res))
                AgentStateBus.log("[响应] list_apps_res (${apps.size} 个可启动应用)")
            }

            "start_app" -> {
                val pkg = cmd.packageName.orEmpty()
                val launchResult = launchPackage(pkg)
                val res = AckResponse(
                    reqId = reqId,
                    ok = launchResult.isSuccess,
                    error = launchResult.exceptionOrNull()?.message
                )
                ws.send(gson.toJson(res))
                AgentStateBus.log("[响应] start_app($pkg) -> ok=${res.ok}")
            }

            "screenshot" -> {
                if (!screenCaptureManager.isReady) {
                    val errAck = AckResponse(
                        reqId = reqId,
                        ok = false,
                        error = "MediaProjection permission not granted yet"
                    )
                    ws.send(gson.toJson(errAck))
                    AgentStateBus.log("[响应] screenshot 失败：未授权屏幕录制权限")
                    return
                }
                val capture = screenCaptureManager.captureLatestFrameAsBase64(maxWidth = 720, quality = 75)
                if (capture != null) {
                    val res = ScreenshotResponse(
                        reqId = reqId,
                        imageBase64 = capture.base64,
                        width = capture.width,
                        height = capture.height
                    )
                    ws.send(gson.toJson(res))
                    AgentStateBus.log("[响应] screenshot_res (${capture.width}x${capture.height}, ${capture.base64.length} chars)")
                } else {
                    ws.send(gson.toJson(AckResponse(reqId = reqId, ok = false, error = "Failed to acquire screen frame")))
                    AgentStateBus.log("[响应] screenshot 采集帧为空")
                }
            }

            "tap" -> {
                val accessibility = AutoTestAccessibilityService.instance
                if (accessibility == null) {
                    ws.send(gson.toJson(AckResponse(reqId = reqId, ok = false, error = "AccessibilityService is not enabled")))
                    AgentStateBus.log("[响应] tap 失败：无障碍服务未开启")
                    return
                }
                val rx = cmd.rx ?: 0.5f
                val ry = cmd.ry ?: 0.5f
                val result = accessibility.performTap(rx, ry)
                val res = AckResponse(
                    reqId = reqId,
                    ok = result.isSuccess,
                    error = result.exceptionOrNull()?.message
                )
                ws.send(gson.toJson(res))
                AgentStateBus.log("[响应] tap($rx, $ry) -> ok=${res.ok}")
            }

            "swipe" -> {
                val accessibility = AutoTestAccessibilityService.instance
                if (accessibility == null) {
                    ws.send(gson.toJson(AckResponse(reqId = reqId, ok = false, error = "AccessibilityService is not enabled")))
                    AgentStateBus.log("[响应] swipe 失败：无障碍服务未开启")
                    return
                }
                val rx1 = cmd.rx1 ?: 0.5f
                val ry1 = cmd.ry1 ?: 0.7f
                val rx2 = cmd.rx2 ?: 0.5f
                val ry2 = cmd.ry2 ?: 0.3f
                val durationMs = cmd.durationMs ?: 500L
                val result = accessibility.performSwipe(rx1, ry1, rx2, ry2, durationMs)
                val res = AckResponse(
                    reqId = reqId,
                    ok = result.isSuccess,
                    error = result.exceptionOrNull()?.message
                )
                ws.send(gson.toJson(res))
                AgentStateBus.log("[响应] swipe($rx1,$ry1 -> $rx2,$ry2, ${durationMs}ms) -> ok=${res.ok}")
            }

            "get_foreground" -> {
                val fgPkg = AutoTestAccessibilityService.instance?.currentForegroundPackage
                    ?.ifBlank { AgentStateBus.foregroundPackage.value }
                    ?: AgentStateBus.foregroundPackage.value
                val res = ForegroundResponse(reqId = reqId, packageName = fgPkg)
                ws.send(gson.toJson(res))
                AgentStateBus.log("[响应] foreground_res -> $fgPkg")
            }

            "pong" -> Unit

            else -> {
                ws.send(gson.toJson(AckResponse(reqId = reqId, ok = false, error = "Unknown command: $type")))
                AgentStateBus.log("[警告] 未知指令类型: $type")
            }
        }
    }

    private fun queryLaunchableApps(): List<AppEntry> {
        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentActivities(
                launcherIntent,
                PackageManager.ResolveInfoFlags.of(0L)
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(launcherIntent, 0)
        }

        val seenPackages = HashSet<String>()
        val results = ArrayList<AppEntry>(resolveInfos.size)
        for (info in resolveInfos) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (!seenPackages.add(pkg)) continue
            val label = info.loadLabel(packageManager)?.toString()?.trim().orEmpty().ifEmpty { pkg }
            results.add(AppEntry(name = label, packageName = pkg))
        }
        return results.sortedBy { it.name.lowercase() }
    }

    private fun launchPackage(pkg: String): Result<Unit> {
        if (pkg.isBlank()) {
            return Result.failure(IllegalArgumentException("Package name is empty"))
        }
        val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
            ?: return Result.failure(IllegalStateException("No launcher activity found for $pkg"))

        return try {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            startActivity(launchIntent)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_screen_capture)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(contentText)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }
}
