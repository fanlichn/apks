package com.example

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class AutoTestAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AutoTestAccessibilityService? = null
            private set
    }

    @Volatile
    var currentForegroundPackage: String = ""
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val initialPkg = rootInActiveWindow?.packageName?.toString()
        if (!initialPkg.isNullOrBlank()) {
            currentForegroundPackage = initialPkg
            AgentStateBus.setForegroundPackage(initialPkg)
        }
        AgentStateBus.log("[无障碍] AutoTestAccessibilityService 已连接")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            if (!pkg.isNullOrBlank()) {
                currentForegroundPackage = pkg
                AgentStateBus.setForegroundPackage(pkg)
            }
        }
    }

    override fun onInterrupt() {
        AgentStateBus.log("[无障碍] AutoTestAccessibilityService 被系统中断")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        AgentStateBus.log("[无障碍] AutoTestAccessibilityService 已断开")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    private fun getRealScreenSize(): Pair<Int, Int> {
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            @Suppress("DEPRECATION")
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }

    suspend fun performTap(rx: Float, ry: Float): Result<Unit> {
        val (screenW, screenH) = getRealScreenSize()
        val x = (rx.coerceIn(0f, 1f) * screenW).coerceIn(0f, (screenW - 1).coerceAtLeast(0).toFloat())
        val y = (ry.coerceIn(0f, 1f) * screenH).coerceIn(0f, (screenH - 1).coerceAtLeast(0).toFloat())

        val path = Path().apply {
            moveTo(x, y)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 50L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        return dispatchGestureAsync(gesture)
    }

    suspend fun performSwipe(
        rx1: Float,
        ry1: Float,
        rx2: Float,
        ry2: Float,
        durationMs: Long
    ): Result<Unit> {
        val (screenW, screenH) = getRealScreenSize()
        val maxX = (screenW - 1).coerceAtLeast(0).toFloat()
        val maxY = (screenH - 1).coerceAtLeast(0).toFloat()

        val startX = (rx1.coerceIn(0f, 1f) * screenW).coerceIn(0f, maxX)
        val startY = (ry1.coerceIn(0f, 1f) * screenH).coerceIn(0f, maxY)
        val endX = (rx2.coerceIn(0f, 1f) * screenW).coerceIn(0f, maxX)
        val endY = (ry2.coerceIn(0f, 1f) * screenH).coerceIn(0f, maxY)
        val safeDuration = durationMs.coerceIn(50L, 60_000L)

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        return dispatchGestureAsync(gesture)
    }

    private suspend fun dispatchGestureAsync(gesture: GestureDescription): Result<Unit> {
        return suspendCancellableCoroutine { cont ->
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) {
                            cont.resume(Result.success(Unit))
                        }
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) {
                            cont.resume(Result.failure(IllegalStateException("Gesture was cancelled by system")))
                        }
                    }
                },
                null
            )
            if (!dispatched && cont.isActive) {
                cont.resume(Result.failure(IllegalStateException("dispatchGesture returned false")))
            }
        }
    }
}
