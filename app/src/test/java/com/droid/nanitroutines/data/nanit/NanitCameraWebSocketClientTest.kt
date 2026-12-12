package com.droid.nanitroutines.data.nanit

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.concurrent.TimeUnit

class NanitCameraWebSocketClientTest {

    private lateinit var server: MockWebServer
    private lateinit var wsBaseUrl: String
    private lateinit var httpClient: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        wsBaseUrl = server.url("/").toString().trimEnd('/').replaceFirst("http://", "ws://")
        httpClient = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        httpClient.dispatcher.executorService.shutdown()
        httpClient.connectionPool.evictAll()
        runCatching { server.shutdown() }
    }

    @Test
    fun `applyCameraRoutine waits for PUT_SETTINGS ACK before sending PUT_CONTROL and ignores unrelated frames`() = runTest {
        val receivedFrames = Collections.synchronizedList(mutableListOf<DecodedCameraFrame>())

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val decoded = NanitProtoCodec.decodeCameraFrame(bytes.toByteArray())
                    receivedFrames.add(decoded)

                    when (decoded.requestType) {
                        NanitProtoCodec.CAM_REQ_PUT_SETTINGS -> {
                            // First send an unrelated keepalive and an unrelated response ID to verify filtering
                            webSocket.send(NanitProtoCodec.encodeCameraKeepalive().toByteString())
                            webSocket.send(
                                encodeResponse(
                                    requestId = 999_999,
                                    requestType = NanitProtoCodec.CAM_REQ_PUT_CONTROL,
                                    statusCode = 200
                                ).toByteString()
                            )
                            // Now send matching PUT_SETTINGS ACK
                            webSocket.send(
                                encodeResponse(
                                    requestId = decoded.requestId!!,
                                    requestType = NanitProtoCodec.CAM_REQ_PUT_SETTINGS,
                                    statusCode = 200
                                ).toByteString()
                            )
                        }
                        NanitProtoCodec.CAM_REQ_PUT_CONTROL -> {
                            webSocket.send(
                                encodeResponse(
                                    requestId = decoded.requestId!!,
                                    requestType = NanitProtoCodec.CAM_REQ_PUT_CONTROL,
                                    statusCode = 200
                                ).toByteString()
                            )
                        }
                    }
                }
            })
        )

        val client = NanitCameraWebSocketClient(
            httpClient = httpClient,
            wsBaseUrl = wsBaseUrl,
            settingsAckTimeoutMs = 2500L,
            controlAckTimeoutMs = 1500L
        )

        val result = client.applyCameraRoutine(
            accessToken = "tok-123",
            cameraUid = "cam-1",
            sleepMode = false,
            nightLightOn = true
        )

        assertTrue("Expected success but got ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals(2, receivedFrames.size)
        assertEquals(NanitProtoCodec.CAM_REQ_PUT_SETTINGS, receivedFrames[0].requestType)
        assertEquals(false, receivedFrames[0].sleepMode)
        assertTrue((receivedFrames[0].requestId ?: 0) >= 10_000)

        assertEquals(NanitProtoCodec.CAM_REQ_PUT_CONTROL, receivedFrames[1].requestType)
        assertEquals(true, receivedFrames[1].nightLightOn)
    }

    @Test
    fun `applyCameraRoutine returns failure when PUT_SETTINGS returns non-2xx and skips PUT_CONTROL`() = runTest {
        val receivedFrames = Collections.synchronizedList(mutableListOf<DecodedCameraFrame>())

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val decoded = NanitProtoCodec.decodeCameraFrame(bytes.toByteArray())
                    receivedFrames.add(decoded)
                    if (decoded.requestType == NanitProtoCodec.CAM_REQ_PUT_SETTINGS) {
                        webSocket.send(
                            encodeResponse(
                                requestId = decoded.requestId!!,
                                requestType = NanitProtoCodec.CAM_REQ_PUT_SETTINGS,
                                statusCode = 500,
                                statusMessage = "Camera internal error"
                            ).toByteString()
                        )
                    }
                }
            })
        )

        val client = NanitCameraWebSocketClient(
            httpClient = httpClient,
            wsBaseUrl = wsBaseUrl,
            settingsAckTimeoutMs = 2000L,
            controlAckTimeoutMs = 1000L
        )

        val result = client.applyCameraRoutine(
            accessToken = "tok-123",
            cameraUid = "cam-1",
            sleepMode = true,
            nightLightOn = false
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("500") == true)
        assertEquals(1, receivedFrames.size)
        assertEquals(NanitProtoCodec.CAM_REQ_PUT_SETTINGS, receivedFrames[0].requestType)
        assertEquals(true, receivedFrames[0].sleepMode)
    }

    @Test
    fun `applyCameraRoutine fails on timeout instead of reporting false success`() = runTest {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    // Intentionally send nothing back to simulate silent drop
                }
            })
        )

        val client = NanitCameraWebSocketClient(
            httpClient = httpClient,
            wsBaseUrl = wsBaseUrl,
            settingsAckTimeoutMs = 400L,
            controlAckTimeoutMs = 400L
        )

        val result = client.applyCameraRoutine(
            accessToken = "tok-123",
            cameraUid = "cam-1",
            sleepMode = false,
            nightLightOn = false
        )

        assertTrue("Expected failure on ACK timeout", result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("timed out") == true)
    }

    @Test
    fun `fetchCameraTelemetry sends GET_SETTINGS GET_SENSOR_DATA and GET_CONTROL and parses values`() = runTest {
        val seenRequestTypes = Collections.synchronizedList(mutableListOf<Int?>())

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val decoded = NanitProtoCodec.decodeCameraFrame(bytes.toByteArray())
                    seenRequestTypes.add(decoded.requestType)
                    when (decoded.requestType) {
                        NanitProtoCodec.CAM_REQ_GET_SETTINGS -> {
                            webSocket.send(
                                encodeSettingsResponse(
                                    requestId = decoded.requestId!!,
                                    sleepMode = false
                                ).toByteString()
                            )
                        }
                        NanitProtoCodec.CAM_REQ_GET_SENSOR_DATA -> {
                            webSocket.send(
                                encodeSensorResponse(
                                    requestId = decoded.requestId!!,
                                    tempMilli = 21_500,
                                    humidityMilli = 49_000
                                ).toByteString()
                            )
                        }
                        NanitProtoCodec.CAM_REQ_GET_CONTROL -> {
                            webSocket.send(
                                encodeControlResponse(
                                    requestId = decoded.requestId!!,
                                    nightLightOn = true
                                ).toByteString()
                            )
                        }
                    }
                }
            })
        )

        val client = NanitCameraWebSocketClient(
            httpClient = httpClient,
            wsBaseUrl = wsBaseUrl
        )

        val res = client.fetchCameraTelemetry("tok-123", "cam-1")
        assertTrue(res.isSuccess)
        val telemetry = res.getOrThrow()
        assertEquals(true, telemetry.cameraAwake)
        assertEquals(true, telemetry.cameraNightLightOn)
        assertNotNull(telemetry.temperatureCelsius)
        assertEquals(21.5f, telemetry.temperatureCelsius!!, 0.01f)
        assertEquals(49.0f, telemetry.humidityPercent!!, 0.01f)
        assertTrue(seenRequestTypes.contains(NanitProtoCodec.CAM_REQ_GET_SETTINGS))
        assertTrue(seenRequestTypes.contains(NanitProtoCodec.CAM_REQ_GET_SENSOR_DATA))
        assertTrue(seenRequestTypes.contains(NanitProtoCodec.CAM_REQ_GET_CONTROL))
    }

    // --- Minimal Protobuf Response Builders ---

    private fun ByteArrayOutputStream.writeVarint(value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                write(v.toInt())
                return
            } else {
                write((v.toInt() and 0x7F) or 0x80)
                v = v ushr 7
            }
        }
    }

    private fun ByteArrayOutputStream.writeInt32(field: Int, value: Int) {
        writeVarint(((field shl 3) or 0).toLong())
        writeVarint(value.toLong())
    }

    private fun ByteArrayOutputStream.writeBool(field: Int, value: Boolean) {
        writeInt32(field, if (value) 1 else 0)
    }

    private fun ByteArrayOutputStream.writeBytes(field: Int, bytes: ByteArray) {
        writeVarint(((field shl 3) or 2).toLong())
        writeVarint(bytes.size.toLong())
        write(bytes)
    }

    private fun encodeResponse(
        requestId: Int,
        requestType: Int,
        statusCode: Int,
        statusMessage: String? = null
    ): ByteArray {
        val resp = ByteArrayOutputStream().apply {
            writeInt32(1, requestId)
            writeInt32(2, requestType)
            writeInt32(3, statusCode)
            if (statusMessage != null) writeBytes(4, statusMessage.encodeToByteArray())
        }
        return ByteArrayOutputStream().apply {
            writeInt32(1, NanitProtoCodec.CAM_MSG_RESPONSE)
            writeBytes(3, resp.toByteArray())
        }.toByteArray()
    }

    private fun encodeSettingsResponse(requestId: Int, sleepMode: Boolean): ByteArray {
        val settings = ByteArrayOutputStream().apply {
            writeBool(11, sleepMode)
        }
        val resp = ByteArrayOutputStream().apply {
            writeInt32(1, requestId)
            writeInt32(2, NanitProtoCodec.CAM_REQ_GET_SETTINGS)
            writeInt32(3, 200)
            writeBytes(6, settings.toByteArray())
        }
        return ByteArrayOutputStream().apply {
            writeInt32(1, NanitProtoCodec.CAM_MSG_RESPONSE)
            writeBytes(3, resp.toByteArray())
        }.toByteArray()
    }

    private fun encodeControlResponse(requestId: Int, nightLightOn: Boolean): ByteArray {
        val ctrl = ByteArrayOutputStream().apply {
            writeInt32(3, if (nightLightOn) 1 else 0)
        }
        val resp = ByteArrayOutputStream().apply {
            writeInt32(1, requestId)
            writeInt32(2, NanitProtoCodec.CAM_REQ_GET_CONTROL)
            writeInt32(3, 200)
            writeBytes(13, ctrl.toByteArray())
        }
        return ByteArrayOutputStream().apply {
            writeInt32(1, NanitProtoCodec.CAM_MSG_RESPONSE)
            writeBytes(3, resp.toByteArray())
        }.toByteArray()
    }

    private fun encodeSensorResponse(requestId: Int, tempMilli: Int, humidityMilli: Int): ByteArray {
        val temp = ByteArrayOutputStream().apply {
            writeInt32(1, 2) // TEMPERATURE
            writeInt32(6, tempMilli)
        }
        val hum = ByteArrayOutputStream().apply {
            writeInt32(1, 3) // HUMIDITY
            writeInt32(6, humidityMilli)
        }
        val resp = ByteArrayOutputStream().apply {
            writeInt32(1, requestId)
            writeInt32(2, NanitProtoCodec.CAM_REQ_GET_SENSOR_DATA)
            writeInt32(3, 200)
            writeBytes(9, temp.toByteArray())
            writeBytes(9, hum.toByteArray())
        }
        return ByteArrayOutputStream().apply {
            writeInt32(1, NanitProtoCodec.CAM_MSG_RESPONSE)
            writeBytes(3, resp.toByteArray())
        }.toByteArray()
    }
}
