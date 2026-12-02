package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExampleRobolectricTest {

    @Test
    fun `read app name from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("GameTestAgent", appName)
    }

    @Test
    fun `protocol gson serialization matches schema`() {
        val gson = Gson()
        val registerJson = gson.toJson(RegisterMessage(deviceId = "pixel-test", screenW = 1080, screenH = 2400))
        assertTrue(registerJson.contains("\"type\":\"register\""))
        assertTrue(registerJson.contains("\"device_id\":\"pixel-test\""))
        assertTrue(registerJson.contains("\"screen_w\":1080"))
        assertTrue(registerJson.contains("\"screen_h\":2400"))

        val cmd = gson.fromJson(
            """{"type":"swipe","req_id":"r-42","rx1":0.2,"ry1":0.7,"rx2":0.3,"ry2":0.6,"duration_ms":1000}""",
            ServerCommand::class.java
        )
        assertEquals("swipe", cmd.type)
        assertEquals("r-42", cmd.reqId)
        assertEquals(0.2f, cmd.rx1 ?: 0f, 0.001f)
        assertEquals(1000L, cmd.durationMs)
    }
}
