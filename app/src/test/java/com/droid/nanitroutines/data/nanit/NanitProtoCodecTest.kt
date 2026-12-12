package com.droid.nanitroutines.data.nanit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NanitProtoCodecTest {

    @Test
    fun `encodeCameraKeepalive encodes message type 0`() {
        val bytes = NanitProtoCodec.encodeCameraKeepalive()
        val decoded = NanitProtoCodec.decodeCameraFrame(bytes)
        assertEquals(NanitProtoCodec.CAM_MSG_KEEPALIVE, decoded.messageType)
    }

    @Test
    fun `encodeCameraPutSettings encodes sleepMode false for Naptime Camera ON`() {
        val bytes = NanitProtoCodec.encodeCameraPutSettings(
            requestId = 42,
            sleepMode = false,
            statusLightOn = false
        )
        val decoded = NanitProtoCodec.decodeCameraFrame(bytes)
        assertEquals(NanitProtoCodec.CAM_MSG_REQUEST, decoded.messageType)
        assertEquals(42, decoded.requestId)
        assertEquals(NanitProtoCodec.CAM_REQ_PUT_SETTINGS, decoded.requestType)
        assertEquals(false, decoded.sleepMode)
        assertEquals(false, decoded.statusLightOn)
    }

    @Test
    fun `encodeCameraPutSettings encodes sleepMode true for Wakeup Camera OFF`() {
        val bytes = NanitProtoCodec.encodeCameraPutSettings(
            requestId = 43,
            sleepMode = true
        )
        val decoded = NanitProtoCodec.decodeCameraFrame(bytes)
        assertEquals(NanitProtoCodec.CAM_MSG_REQUEST, decoded.messageType)
        assertEquals(43, decoded.requestId)
        assertEquals(NanitProtoCodec.CAM_REQ_PUT_SETTINGS, decoded.requestType)
        assertEquals(true, decoded.sleepMode)
    }

    @Test
    fun `encodeCameraPutControl encodes nightLight toggle`() {
        val bytesOn = NanitProtoCodec.encodeCameraPutControl(
            requestId = 55,
            nightLightOn = true,
            timeoutSeconds = 1800
        )
        val decodedOn = NanitProtoCodec.decodeCameraFrame(bytesOn)
        assertEquals(NanitProtoCodec.CAM_MSG_REQUEST, decodedOn.messageType)
        assertEquals(55, decodedOn.requestId)
        assertEquals(NanitProtoCodec.CAM_REQ_PUT_CONTROL, decodedOn.requestType)
        assertEquals(true, decodedOn.nightLightOn)
    }

    @Test
    fun `encodeSoundLightPutSettings encodes Naptime Rain sound and warm light`() {
        val payload = SoundLightSettingsPayload(
            isOn = true,
            noSound = false,
            track = "Rain",
            volume = 0.45f,
            brightness = 0.20f,
            noColor = false,
            hue = 0.08f,
            saturation = 0.75f
        )
        val bytes = NanitProtoCodec.encodeSoundLightPutSettings(
            requestId = 7,
            payload = payload,
            sessionId = "sess-nap-1"
        )
        val decoded = NanitProtoCodec.decodeSoundLightFrame(bytes)
        assertEquals(7, decoded.requestId)
        val s = decoded.settings
        assertNotNull(s)
        assertEquals(true, s!!.isOn)
        assertEquals(false, s.noSound)
        assertEquals("Rain", s.track)
        assertEquals(0.45f, s.volume!!, 0.001f)
        assertEquals(0.20f, s.brightness!!, 0.001f)
        assertEquals(false, s.noColor)
        assertEquals(0.08f, s.hue!!, 0.001f)
        assertEquals(0.75f, s.saturation!!, 0.001f)
    }

    @Test
    fun `encodeSoundLightPutSettings encodes Wakeup power off`() {
        val payload = SoundLightSettingsPayload(
            isOn = false,
            noSound = true,
            brightness = 0.0f
        )
        val bytes = NanitProtoCodec.encodeSoundLightPutSettings(
            requestId = 8,
            payload = payload
        )
        val decoded = NanitProtoCodec.decodeSoundLightFrame(bytes)
        assertEquals(8, decoded.requestId)
        val s = decoded.settings
        assertNotNull(s)
        assertFalse(s!!.isOn ?: true)
        assertTrue(s.noSound ?: false)
        assertEquals(0.0f, s.brightness ?: 1.0f, 0.001f)
    }

    @Test
    fun `encodeCameraGetSettings includes GetSettings all true submessage on field 6`() {
        val bytes = NanitProtoCodec.encodeCameraGetSettings(requestId = 12345)
        val decoded = NanitProtoCodec.decodeCameraFrame(bytes)
        assertEquals(NanitProtoCodec.CAM_MSG_REQUEST, decoded.messageType)
        assertEquals(12345, decoded.requestId)
        assertEquals(NanitProtoCodec.CAM_REQ_GET_SETTINGS, decoded.requestType)

        // Verify raw wire payload contains Request field 6 (tag = (6 shl 3) | 2 = 0x32) with length 2 and {1: true} -> 0x08, 0x01
        val expectedSub = byteArrayOf(0x32, 0x02, 0x08, 0x01)
        assertTrue(
            "Expected GetSettings(all=true) field 6 bytes in frame",
            bytes.toList().windowed(expectedSub.size).any { it == expectedSub.toList() }
        )
    }

    @Test
    fun `encodeCameraGetControl encodes CAM_REQ_GET_CONTROL with night_light query on field 17`() {
        val bytes = NanitProtoCodec.encodeCameraGetControl(requestId = 23456)
        val decoded = NanitProtoCodec.decodeCameraFrame(bytes)
        assertEquals(NanitProtoCodec.CAM_MSG_REQUEST, decoded.messageType)
        assertEquals(23456, decoded.requestId)
        assertEquals(NanitProtoCodec.CAM_REQ_GET_CONTROL, decoded.requestType)

        // Field 17, wire type 2 => tag varint = (17 shl 3) | 2 = 138 = [0x8A, 0x01], length 2, {field 2 (night_light) = true} -> [0x10, 0x01]
        val expectedSub = byteArrayOf(0x8A.toByte(), 0x01, 0x02, 0x10, 0x01)
        assertTrue(
            "Expected GetControl(night_light=true) field 17 bytes in frame",
            bytes.toList().windowed(expectedSub.size).any { it == expectedSub.toList() }
        )
    }
}
