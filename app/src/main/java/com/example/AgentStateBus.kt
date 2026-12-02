package com.example

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING
}

object AgentStateBus {
    private const val MAX_LOG_LINES = 250
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private val _connectionStatus = MutableStateFlow(ConnectionStatus.DISCONNECTED)
    val connectionStatus: StateFlow<ConnectionStatus> = _connectionStatus.asStateFlow()

    private val _mediaProjectionReady = MutableStateFlow(false)
    val mediaProjectionReady: StateFlow<Boolean> = _mediaProjectionReady.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _foregroundPackage = MutableStateFlow("")
    val foregroundPackage: StateFlow<String> = _foregroundPackage.asStateFlow()

    fun setConnectionStatus(status: ConnectionStatus) {
        _connectionStatus.value = status
    }

    fun setMediaProjectionReady(ready: Boolean) {
        _mediaProjectionReady.value = ready
    }

    fun setForegroundPackage(pkg: String) {
        _foregroundPackage.value = pkg
    }

    @Synchronized
    fun log(message: String) {
        val stamp = timeFormat.format(Date())
        val line = "[$stamp] $message"
        val updated = (_logs.value + line).takeLast(MAX_LOG_LINES)
        _logs.value = updated
    }

    @Synchronized
    fun clearLogs() {
        _logs.value = emptyList()
    }
}
