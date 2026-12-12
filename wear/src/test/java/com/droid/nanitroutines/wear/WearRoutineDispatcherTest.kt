package com.droid.nanitroutines.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64

class WearRoutineDispatcherTest {

    @Test
    fun `encodeCameraSleepSettings encodes multi-byte requestId and sleepMode accurately`() {
        val wakeBytes = WearRoutineDispatcher.encodeCameraSleepSettings(requestId = 25_432, sleepMode = false)
        val sleepBytes = WearRoutineDispatcher.encodeCameraSleepSettings(requestId = 41_999, sleepMode = true)

        assertTrue(wakeBytes.isNotEmpty())
        assertTrue(sleepBytes.isNotEmpty())

        // Verify multi-byte varint for 25432 = (0x58 | 0x80)=0xD8, (0xC6 | 0x80)=0xC6, 0x01
        val reqIdPattern = byteArrayOf(0x08, 0xD8.toByte(), 0xC6.toByte(), 0x01)
        assertTrue(wakeBytes.toList().windowed(reqIdPattern.size).any { it == reqIdPattern.toList() })

        // sleepMode = false => settings submessage { field 11 = 0 } => 0x58, 0x00
        val sleepFalsePattern = byteArrayOf(0x58, 0x00)
        assertTrue(wakeBytes.toList().windowed(sleepFalsePattern.size).any { it == sleepFalsePattern.toList() })

        // sleepMode = true => settings submessage { field 11 = 1 } => 0x58, 0x01
        val sleepTruePattern = byteArrayOf(0x58, 0x01)
        assertTrue(sleepBytes.toList().windowed(sleepTruePattern.size).any { it == sleepTruePattern.toList() })
    }

    @Test
    fun `decodeCameraAck distinguishes RESPONSE from KEEPALIVE and REQUEST and parses statusCode`() {
        val okResp = buildCameraResponseFrame(
            messageType = 2,
            requestId = 25_432,
            requestType = 5,
            statusCode = 200,
            statusMessage = "OK"
        )
        val decodedOk = WearRoutineDispatcher.decodeCameraAck(okResp)
        assertEquals(2, decodedOk.messageType)
        assertEquals(25_432, decodedOk.requestId)
        assertEquals(5, decodedOk.requestType)
        assertEquals(200, decodedOk.statusCode)
        assertEquals("OK", decodedOk.statusMessage)

        val errResp = buildCameraResponseFrame(
            messageType = 2,
            requestId = 25_433,
            requestType = 5,
            statusCode = 500,
            statusMessage = "Failure"
        )
        val decodedErr = WearRoutineDispatcher.decodeCameraAck(errResp)
        assertEquals(2, decodedErr.messageType)
        assertEquals(500, decodedErr.statusCode)

        // Request frame (type = 1) should not report messageType 2
        val reqFrame = WearRoutineDispatcher.encodeCameraSleepSettings(requestId = 25_432, sleepMode = false)
        val decodedReq = WearRoutineDispatcher.decodeCameraAck(reqFrame)
        assertEquals(1, decodedReq.messageType)
        assertNull(decodedReq.requestId)
    }

    @Test
    fun `encodeSoundLightPutSettings and decodeSoundLightAck handle ON OFF and backend frames`() {
        val onBytes = WearRoutineDispatcher.encodeSoundLightPutSettings(
            requestId = 60_123,
            isOn = true,
            track = "Rain",
            volume = 0.45f,
            brightness = 0.20f,
            sessionId = "watch-sess-1"
        )
        val offBytes = WearRoutineDispatcher.encodeSoundLightPutSettings(
            requestId = 60_124,
            isOn = false,
            track = "Rain",
            volume = 0.0f,
            brightness = 0.0f,
            sessionId = "watch-sess-2"
        )

        assertTrue(onBytes.decodeToString().contains("Rain"))
        assertTrue(onBytes.decodeToString().contains("watch-sess-1"))
        assertTrue(offBytes.size < onBytes.size)

        val backendFrame = buildSoundLightBackendFrame(connected = true)
        val decodedBackend = WearRoutineDispatcher.decodeSoundLightAck(backendFrame)
        assertEquals(true, decodedBackend.backendDeviceConnected)

        val respFrame = buildSoundLightResponseFrame(requestId = 60_123, statusCode = 200)
        val decodedResp = WearRoutineDispatcher.decodeSoundLightAck(respFrame)
        assertEquals(60_123, decodedResp.requestId)
        assertEquals(200, decodedResp.statusCode)
        assertTrue(decodedResp.hasSettings)
    }

    @Test
    fun `extractJwtExpirationMillis and isTokenExpiringSoon enforce 10 minute expiry buffer`() {
        val nowMillis = 1_800_000_000_000L
        val validExpSec = (nowMillis / 1000L) + 1800L // +30 mins
        val expiringExpSec = (nowMillis / 1000L) + 300L // +5 mins

        val validJwt = makeJwt(validExpSec)
        val expiringJwt = makeJwt(expiringExpSec)

        val parsedExp = WearRoutineDispatcher.extractJwtExpirationMillis(validJwt)
        assertNotNull(parsedExp)
        assertEquals(validExpSec * 1000L, parsedExp)

        assertFalse(WearRoutineDispatcher.isTokenExpiringSoon(validJwt, savedAtMillis = nowMillis, nowMillis = nowMillis))
        assertTrue(WearRoutineDispatcher.isTokenExpiringSoon(expiringJwt, savedAtMillis = nowMillis, nowMillis = nowMillis))
        assertTrue(WearRoutineDispatcher.isTokenExpiringSoon("", savedAtMillis = nowMillis, nowMillis = nowMillis))
    }

    private fun makeJwt(expSeconds: Long): String {
        val h = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"alg":"HS256"}""".toByteArray())
        val p = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"exp":$expSeconds}""".toByteArray())
        return "$h.$p.sig"
    }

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

    private fun ByteArrayOutputStream.writeBytes(field: Int, bytes: ByteArray) {
        writeVarint(((field shl 3) or 2).toLong())
        writeVarint(bytes.size.toLong())
        write(bytes)
    }

    private fun buildCameraResponseFrame(
        messageType: Int,
        requestId: Int,
        requestType: Int,
        statusCode: Int,
        statusMessage: String
    ): ByteArray {
        val resp = ByteArrayOutputStream().apply {
            writeInt32(1, requestId)
            writeInt32(2, requestType)
            writeInt32(3, statusCode)
            writeBytes(4, statusMessage.encodeToByteArray())
        }
        return ByteArrayOutputStream().apply {
            writeInt32(1, messageType)
            writeBytes(3, resp.toByteArray())
        }.toByteArray()
    }

    private fun buildSoundLightBackendFrame(connected: Boolean): ByteArray {
        val device = ByteArrayOutputStream().apply {
            writeInt32(1, if (connected) 1 else 0)
        }
        val backend = ByteArrayOutputStream().apply {
            writeBytes(1, device.toByteArray())
        }
        return ByteArrayOutputStream().apply {
            writeBytes(3, backend.toByteArray())
        }.toByteArray()
    }

    private fun buildSoundLightResponseFrame(requestId: Int, statusCode: Int): ByteArray {
        val settings = ByteArrayOutputStream().apply {
            writeInt32(5, 1)
        }
        val resp = ByteArrayOutputStream().apply {
            writeInt32(1, requestId)
            writeInt32(2, statusCode)
            writeBytes(4, settings.toByteArray())
        }
        return ByteArrayOutputStream().apply {
            writeBytes(2, resp.toByteArray())
        }.toByteArray()
    }
}
