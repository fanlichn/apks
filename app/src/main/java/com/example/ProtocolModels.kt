package com.example

import com.google.gson.annotations.SerializedName

data class RegisterMessage(
    @SerializedName("type") val type: String = "register",
    @SerializedName("device_id") val deviceId: String,
    @SerializedName("screen_w") val screenW: Int,
    @SerializedName("screen_h") val screenH: Int
)

data class PingMessage(
    @SerializedName("type") val type: String = "ping"
)

data class ServerCommand(
    @SerializedName("type") val type: String? = null,
    @SerializedName("req_id") val reqId: String? = null,
    @SerializedName("package") val packageName: String? = null,
    @SerializedName("rx") val rx: Float? = null,
    @SerializedName("ry") val ry: Float? = null,
    @SerializedName("rx1") val rx1: Float? = null,
    @SerializedName("ry1") val ry1: Float? = null,
    @SerializedName("rx2") val rx2: Float? = null,
    @SerializedName("ry2") val ry2: Float? = null,
    @SerializedName("duration_ms") val durationMs: Long? = null
)

data class AppEntry(
    @SerializedName("name") val name: String,
    @SerializedName("package") val packageName: String
)

data class ListAppsResponse(
    @SerializedName("type") val type: String = "list_apps_res",
    @SerializedName("req_id") val reqId: String,
    @SerializedName("apps") val apps: List<AppEntry>
)

data class AckResponse(
    @SerializedName("type") val type: String = "ack",
    @SerializedName("req_id") val reqId: String,
    @SerializedName("ok") val ok: Boolean,
    @SerializedName("error") val error: String? = null
)

data class ScreenshotResponse(
    @SerializedName("type") val type: String = "screenshot_res",
    @SerializedName("req_id") val reqId: String,
    @SerializedName("image_base64") val imageBase64: String,
    @SerializedName("width") val width: Int,
    @SerializedName("height") val height: Int
)

data class ForegroundResponse(
    @SerializedName("type") val type: String = "foreground_res",
    @SerializedName("req_id") val reqId: String,
    @SerializedName("package") val packageName: String
)
