package com.droid.nanitroutines.wear

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.wear.tiles.TileService
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

data class WearCameraAck(
    val messageType: Int,
    val requestId: Int? = null,
    val requestType: Int? = null,
    val statusCode: Int? = null,
    val statusMessage: String? = null
)

data class WearSoundLightAck(
    val requestId: Int? = null,
    val statusCode: Int? = null,
    val backendDeviceConnected: Boolean? = null,
    val hasSettings: Boolean = false
)

object WearRoutineDispatcher {

    private const val PREFS_NAME = "wear_routine_prefs"
    private const val KEY_LAST_STATUS = "last_status"
    const val PREFS_NAME_PUBLIC = PREFS_NAME
    const val KEY_LAST_STATUS_PUBLIC = KEY_LAST_STATUS

    const val PATH_RUN_ROUTINE = "/nanit_routines/run_routine"
    const val PATH_ROUTINE_RESULT = "/nanit_routines/routine_result"
    const val PATH_AUTH_SYNC = "/nanit_routines/auth_sync"
    const val PATH_TOKEN_UPDATE = "/nanit_routines/token_update"

    private const val PROACTIVE_REFRESH_AGE_MS = 45 * 60 * 1000L
    private const val JWT_EXPIRY_BUFFER_MS = 10 * 60 * 1000L

    private const val WIRE_VARINT = 0
    private const val WIRE_FIXED64 = 1
    private const val WIRE_LEN = 2
    private const val WIRE_FIXED32 = 5

    private val EXP_CLAIM_REGEX = Regex("\"exp\"\\s*:\\s*(\\d+)")
    private val refreshMutex = Mutex()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private class HttpUnauthorizedException(val code: Int, message: String) : IllegalStateException(message)

    fun getLastStatus(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LAST_STATUS, "Ready • Tap to trigger").orEmpty()
    }

    fun setLastStatus(context: Context, status: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_STATUS, status)
            .apply()
    }

    fun saveSyncedAuth(
        context: Context,
        accessToken: String,
        refreshToken: String,
        cameraUid: String,
        speakerUid: String,
        soundTrack: String,
        soundVolume: Float,
        lightBrightness: Float
    ) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString("access_token", accessToken)
            .putString("refresh_token", refreshToken)
            .putLong("access_token_ts", System.currentTimeMillis())
            .putString("camera_uid", cameraUid)
            .putString("speaker_uid", speakerUid)
            .putString("sound_track", soundTrack)
            .putFloat("sound_volume", soundVolume)
            .putFloat("light_brightness", lightBrightness)
            .apply()
    }

    fun vibrateWatch(context: Context, doublePulse: Boolean = false) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return

            if (doublePulse) {
                vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0L, 45L, 65L, 55L), -1))
            } else {
                vibrator.vibrate(VibrationEffect.createOneShot(55L, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Exception) {
        }
    }

    fun triggerRoutineAsync(
        context: Context,
        routineType: String,
        onStatusChanged: ((String) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        val isWakeup = routineType.equals("WAKEUP", ignoreCase = true)
        val label = if (isWakeup) "Nanit off" else "Nanit on"

        // 1. Immediate haptic vibration on wrist + optimistic Tile status
        vibrateWatch(appCtx, doublePulse = false)
        val startingStatus = "⏳ Starting $label..."
        setLastStatus(appCtx, startingStatus)
        onStatusChanged?.invoke(startingStatus)

        scope.launch {
            try {
                // Path A: Send via Wearable Data Layer to paired Pixel Phone if connected
                val nodes = runCatching { Wearable.getNodeClient(appCtx).connectedNodes.await() }
                    .getOrDefault(emptyList())

                if (nodes.isNotEmpty()) {
                    val payload = routineType.uppercase().encodeToByteArray()
                    for (node in nodes) {
                        Wearable.getMessageClient(appCtx)
                            .sendMessage(node.id, PATH_RUN_ROUTINE, payload)
                            .await()
                    }
                    val sentStatus = "✓ $label Sent"
                    setLastStatus(appCtx, sentStatus)
                    onStatusChanged?.invoke(sentStatus)
                    TileService.getUpdater(appCtx).requestUpdate(KipsRoomTileService::class.java)
                    return@launch
                }

                // Path B (Standalone Fallback over Watch Wi-Fi/LTE if phone isn't nearby):
                val (standaloneOk, finalStatus) = executeStandaloneOnWatch(appCtx, isWakeup = isWakeup)
                if (standaloneOk) {
                    vibrateWatch(appCtx, doublePulse = true)
                }
                setLastStatus(appCtx, finalStatus)
                onStatusChanged?.invoke(finalStatus)
                TileService.getUpdater(appCtx).requestUpdate(KipsRoomTileService::class.java)
            } catch (_: Exception) {
                val errStatus = "⚠️ Check Connection"
                setLastStatus(appCtx, errStatus)
                onStatusChanged?.invoke(errStatus)
                TileService.getUpdater(appCtx).requestUpdate(KipsRoomTileService::class.java)
            }
        }
    }

    // =========================================================================
    // Pure-Kotlin Helpers (JWT & Protobuf Wire Codecs)
    // =========================================================================

    fun extractJwtExpirationMillis(jwt: String): Long? {
        return try {
            val parts = jwt.trim().split(".")
            if (parts.size < 2) return null
            val payloadJson = String(Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8)
            val expSeconds = EXP_CLAIM_REGEX.find(payloadJson)?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (expSeconds != null && expSeconds > 0L) expSeconds * 1000L else null
        } catch (_: Exception) {
            null
        }
    }

    fun isTokenExpiringSoon(
        jwt: String,
        savedAtMillis: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        if (jwt.isBlank()) return true
        val jwtExpMillis = extractJwtExpirationMillis(jwt)
        if (jwtExpMillis != null) {
            return nowMillis >= (jwtExpMillis - JWT_EXPIRY_BUFFER_MS)
        }
        if (savedAtMillis <= 0L) return true
        return (nowMillis - savedAtMillis) >= PROACTIVE_REFRESH_AGE_MS
    }

    fun encodeCameraSleepSettings(requestId: Int, sleepMode: Boolean): ByteArray {
        val settingsOut = ByteArrayOutputStream().apply {
            writeBoolField(11, sleepMode)
        }
        val reqOut = ByteArrayOutputStream().apply {
            writeInt32Field(1, requestId)
            writeInt32Field(2, 5) // PUT_SETTINGS
            writeBytesField(5, settingsOut.toByteArray())
        }
        val msgOut = ByteArrayOutputStream().apply {
            writeInt32Field(1, 1) // REQUEST
            writeBytesField(2, reqOut.toByteArray())
        }
        return msgOut.toByteArray()
    }

    fun decodeCameraAck(bytes: ByteArray): WearCameraAck {
        var messageType = 0
        var requestId: Int? = null
        var requestType: Int? = null
        var statusCode: Int? = null
        var statusMessage: String? = null

        forEachField(bytes) { field, wire, value ->
            when {
                field == 1 && wire == WIRE_VARINT -> messageType = (value as Long).toInt()
                field == 3 && wire == WIRE_LEN -> {
                    forEachField(value as ByteArray) { rf, rw, rv ->
                        when {
                            rf == 1 && rw == WIRE_VARINT -> requestId = (rv as Long).toInt()
                            rf == 2 && rw == WIRE_VARINT -> requestType = (rv as Long).toInt()
                            rf == 3 && rw == WIRE_VARINT -> statusCode = (rv as Long).toInt()
                            rf == 4 && rw == WIRE_LEN -> statusMessage = (rv as ByteArray).decodeToString()
                        }
                    }
                }
            }
        }

        return WearCameraAck(
            messageType = messageType,
            requestId = requestId,
            requestType = requestType,
            statusCode = statusCode,
            statusMessage = statusMessage
        )
    }

    fun encodeSoundLightPutSettings(
        requestId: Int,
        isOn: Boolean,
        track: String,
        volume: Float,
        brightness: Float,
        sessionId: String = ""
    ): ByteArray {
        val settingsOut = ByteArrayOutputStream()
        if (!isOn) {
            settingsOut.writeBoolField(5, false)
        } else {
            settingsOut.writeFloatField(1, brightness.coerceIn(0f, 1f))
            val colorOut = ByteArrayOutputStream().apply {
                writeBoolField(1, false)
                writeFloatField(2, 0.08f)
                writeFloatField(3, 0.75f)
            }
            settingsOut.writeBytesField(2, colorOut.toByteArray())
            settingsOut.writeFloatField(3, volume.coerceIn(0f, 1f))
            val soundOut = ByteArrayOutputStream().apply {
                writeBoolField(1, false)
                writeStringField(2, track.ifBlank { "Rain" })
            }
            settingsOut.writeBytesField(4, soundOut.toByteArray())
            settingsOut.writeBoolField(5, true)
        }

        val reqOut = ByteArrayOutputStream().apply {
            writeInt32Field(1, requestId)
            writeBytesField(6, settingsOut.toByteArray())
            if (sessionId.isNotBlank()) {
                writeStringField(200, sessionId)
            }
        }

        val msgOut = ByteArrayOutputStream().apply {
            writeBytesField(1, reqOut.toByteArray())
        }
        return msgOut.toByteArray()
    }

    fun decodeSoundLightAck(bytes: ByteArray): WearSoundLightAck {
        var requestId: Int? = null
        var statusCode: Int? = null
        var backendDeviceConnected: Boolean? = null
        var hasSettings = false

        forEachField(bytes) { field, wire, value ->
            when {
                field == 2 && wire == WIRE_LEN -> {
                    forEachField(value as ByteArray) { rf, rw, rv ->
                        when {
                            rf == 1 && rw == WIRE_VARINT -> requestId = (rv as Long).toInt()
                            rf == 2 && rw == WIRE_VARINT -> statusCode = (rv as Long).toInt()
                            rf == 4 && rw == WIRE_LEN -> hasSettings = true
                        }
                    }
                }
                field == 3 && wire == WIRE_LEN -> {
                    forEachField(value as ByteArray) { bf, bw, bv ->
                        if (bf == 1 && bw == WIRE_LEN) {
                            forEachField(bv as ByteArray) { df, dw, dv ->
                                if (df == 1 && dw == WIRE_VARINT) {
                                    backendDeviceConnected = ((dv as Long).toInt() == 1)
                                }
                            }
                        }
                    }
                }
            }
        }

        return WearSoundLightAck(
            requestId = requestId,
            statusCode = statusCode,
            backendDeviceConnected = backendDeviceConnected,
            hasSettings = hasSettings
        )
    }

    // =========================================================================
    // Standalone Watch Execution & Token Rotation Sync
    // =========================================================================

    private suspend fun refreshWatchToken(
        context: Context,
        prefs: SharedPreferences,
        failedToken: String? = null
    ): String? = refreshMutex.withLock {
        val currentAccess = prefs.getString("access_token", "").orEmpty()
        val currentRefresh = prefs.getString("refresh_token", "").orEmpty()
        val savedAt = prefs.getLong("access_token_ts", 0L)

        if (failedToken != null &&
            currentAccess.isNotBlank() &&
            currentAccess != failedToken &&
            !isTokenExpiringSoon(currentAccess, savedAt)
        ) {
            return@withLock currentAccess
        }

        if (currentRefresh.isBlank()) return@withLock null

        return@withLock runCatching {
            val body = JSONObject().put("refresh_token", currentRefresh).toString()
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            val req = Request.Builder()
                .url("https://api.nanit.com/tokens/refresh")
                .header("nanit-api-version", "1")
                .header("Content-Type", "application/json")
                .post(body)
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val json = JSONObject(resp.body?.string().orEmpty())
                val freshAccess = json.optString("access_token")
                if (freshAccess.isBlank()) return@use null
                val freshRefresh = json.optString("refresh_token").ifBlank { currentRefresh }
                val updatedAt = System.currentTimeMillis()

                prefs.edit()
                    .putString("access_token", freshAccess)
                    .putString("refresh_token", freshRefresh)
                    .putLong("access_token_ts", updatedAt)
                    .apply()

                pushTokenUpdateToPhone(context, freshAccess, freshRefresh, updatedAt)
                freshAccess
            }
        }.getOrNull()
    }

    private suspend fun pushTokenUpdateToPhone(
        context: Context,
        accessToken: String,
        refreshToken: String,
        updatedAt: Long
    ) {
        runCatching {
            val dataReq = PutDataMapRequest.create(PATH_TOKEN_UPDATE).apply {
                dataMap.putString("access_token", accessToken)
                dataMap.putString("refresh_token", refreshToken)
                dataMap.putLong("updated_at", updatedAt)
            }.asPutDataRequest().setUrgent()
            Wearable.getDataClient(context).putDataItem(dataReq).await()

            val nodes = Wearable.getNodeClient(context).connectedNodes.await()
            if (nodes.isNotEmpty()) {
                val payload = JSONObject()
                    .put("access_token", accessToken)
                    .put("refresh_token", refreshToken)
                    .put("updated_at", updatedAt)
                    .toString()
                    .encodeToByteArray()
                for (node in nodes) {
                    Wearable.getMessageClient(context)
                        .sendMessage(node.id, PATH_TOKEN_UPDATE, payload)
                        .await()
                }
            }
        }
    }

    private suspend fun executeStandaloneOnWatch(
        context: Context,
        isWakeup: Boolean
    ): Pair<Boolean, String> {
        val label = if (isWakeup) "Nanit off" else "Nanit on"
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var accessToken = prefs.getString("access_token", "").orEmpty()
        val savedAt = prefs.getLong("access_token_ts", 0L)
        val cameraUid = prefs.getString("camera_uid", "").orEmpty()
        val speakerUid = prefs.getString("speaker_uid", "").orEmpty()
        val soundTrack = prefs.getString("sound_track", "Rain").orEmpty().ifBlank { "Rain" }
        val soundVolume = prefs.getFloat("sound_volume", 0.45f)
        val lightBrightness = prefs.getFloat("light_brightness", 0.20f)

        if (accessToken.isBlank() || isTokenExpiringSoon(accessToken, savedAt)) {
            val refreshed = refreshWatchToken(context, prefs)
            if (!refreshed.isNullOrBlank()) {
                accessToken = refreshed
            }
        }

        if (accessToken.isBlank() || (cameraUid.isBlank() && speakerUid.isBlank())) {
            return false to "⚠️ Open Phone App once"
        }

        return coroutineScope {
            val cameraDeferred = if (cameraUid.isNotBlank()) {
                async {
                    executeCameraWithRetry(context, prefs, accessToken, cameraUid, isWakeup)
                }
            } else {
                null
            }

            val soundLightDeferred = if (speakerUid.isNotBlank()) {
                async {
                    executeSoundLightWithRetry(
                        context = context,
                        prefs = prefs,
                        initialToken = accessToken,
                        speakerUid = speakerUid,
                        isOn = !isWakeup,
                        track = soundTrack,
                        volume = soundVolume,
                        brightness = lightBrightness
                    )
                }
            } else {
                null
            }

            val camOk = cameraDeferred?.await() ?: true
            val slOk = soundLightDeferred?.await() ?: true

            when {
                !camOk -> false to "⚠️ Camera Failed"
                !slOk -> false to "⚠️ Sound+Light Failed"
                else -> true to "✓ $label Active"
            }
        }
    }

    private suspend fun executeCameraWithRetry(
        context: Context,
        prefs: SharedPreferences,
        initialToken: String,
        cameraUid: String,
        sleepMode: Boolean
    ): Boolean {
        val first = sendCameraCommandOnce(initialToken, cameraUid, sleepMode)
        if (first.isSuccess) return true
        if (first.exceptionOrNull() is HttpUnauthorizedException) {
            val fresh = refreshWatchToken(context, prefs, failedToken = initialToken)
            if (!fresh.isNullOrBlank()) {
                return sendCameraCommandOnce(fresh, cameraUid, sleepMode).isSuccess
            }
        }
        return false
    }

    private suspend fun sendCameraCommandOnce(
        token: String,
        cameraUid: String,
        sleepMode: Boolean
    ): Result<Unit> = runCatching {
        val reqId = Random.nextInt(10_000, 50_000)
        val ackDeferred = CompletableDeferred<WearCameraAck>()
        val req = Request.Builder()
            .url("wss://api.nanit.com/focus/cameras/$cameraUid/user_connect")
            .header("Authorization", "Bearer $token")
            .build()

        val ws = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(encodeCameraSleepSettings(reqId, sleepMode).toByteString())
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val ack = decodeCameraAck(bytes.toByteArray())
                if (ack.messageType == 2 &&
                    ack.requestId == reqId &&
                    (ack.requestType == null || ack.requestType == 5) &&
                    !ackDeferred.isCompleted
                ) {
                    ackDeferred.complete(ack)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!ackDeferred.isCompleted) {
                    ackDeferred.completeExceptionally(IllegalStateException("Camera closing ($code)"))
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!ackDeferred.isCompleted) {
                    ackDeferred.completeExceptionally(IllegalStateException("Camera closed ($code)"))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!ackDeferred.isCompleted) {
                    val code = response?.code
                    val ex = if (code == 401 || code == 403) {
                        HttpUnauthorizedException(code, "Camera auth expired ($code)")
                    } else {
                        t
                    }
                    ackDeferred.completeExceptionally(ex)
                }
            }
        })

        try {
            val ack = withTimeoutOrNull(8000L) { ackDeferred.await() }
                ?: throw IllegalStateException("Camera command timed out")
            if (ack.statusCode != null && ack.statusCode !in 200..299) {
                throw IllegalStateException("Camera error ${ack.statusCode}: ${ack.statusMessage}")
            }
        } finally {
            ws.close(1000, "Done")
        }
    }

    private suspend fun executeSoundLightWithRetry(
        context: Context,
        prefs: SharedPreferences,
        initialToken: String,
        speakerUid: String,
        isOn: Boolean,
        track: String,
        volume: Float,
        brightness: Float
    ): Boolean {
        val first = sendSoundLightCommandOnce(initialToken, speakerUid, isOn, track, volume, brightness)
        if (first.isSuccess) return true
        if (first.exceptionOrNull() is HttpUnauthorizedException) {
            val fresh = refreshWatchToken(context, prefs, failedToken = initialToken)
            if (!fresh.isNullOrBlank()) {
                return sendSoundLightCommandOnce(fresh, speakerUid, isOn, track, volume, brightness).isSuccess
            }
        }
        return false
    }

    private suspend fun sendSoundLightCommandOnce(
        token: String,
        speakerUid: String,
        isOn: Boolean,
        track: String,
        volume: Float,
        brightness: Float
    ): Result<Unit> = runCatching {
        val reqId = Random.nextInt(50_000, 90_000)
        val sessionId = UUID.randomUUID().toString()
        val ackDeferred = CompletableDeferred<WearSoundLightAck>()
        val commandSent = AtomicBoolean(false)

        val req = Request.Builder()
            .url("wss://remote.nanit.com/speakers/$speakerUid/user_connect/")
            .header("Authorization", "token $token")
            .build()

        fun sendSettingsOnce(webSocket: WebSocket) {
            if (commandSent.compareAndSet(false, true)) {
                val frame = encodeSoundLightPutSettings(
                    requestId = reqId,
                    isOn = isOn,
                    track = track,
                    volume = volume,
                    brightness = brightness,
                    sessionId = sessionId
                )
                webSocket.send(frame.toByteString())
            }
        }

        val ws = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                scope.launch {
                    delay(1500L)
                    if (!ackDeferred.isCompleted) {
                        sendSettingsOnce(webSocket)
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val ack = decodeSoundLightAck(bytes.toByteArray())
                if (ack.backendDeviceConnected == true) {
                    sendSettingsOnce(webSocket)
                }
                if ((ack.requestId == reqId || ack.statusCode != null || ack.hasSettings) &&
                    !ackDeferred.isCompleted
                ) {
                    ackDeferred.complete(ack)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!ackDeferred.isCompleted) {
                    ackDeferred.completeExceptionally(IllegalStateException("Sound+Light closing ($code)"))
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!ackDeferred.isCompleted) {
                    ackDeferred.completeExceptionally(IllegalStateException("Sound+Light closed ($code)"))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!ackDeferred.isCompleted) {
                    val code = response?.code
                    val ex = if (code == 401 || code == 403) {
                        HttpUnauthorizedException(code, "Sound+Light auth expired ($code)")
                    } else {
                        t
                    }
                    ackDeferred.completeExceptionally(ex)
                }
            }
        })

        try {
            val ack = withTimeoutOrNull(8000L) { ackDeferred.await() }
                ?: throw IllegalStateException("Sound+Light command timed out")
            if (ack.statusCode != null && ack.statusCode !in 200..299 && ack.statusCode != 0) {
                throw IllegalStateException("Sound+Light error ${ack.statusCode}")
            }
        } finally {
            ws.close(1000, "Done")
        }
    }

    // =========================================================================
    // Low-level Protobuf Wire Writers & Readers
    // =========================================================================

    private fun ByteArrayOutputStream.writeVarint(value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                write(v.toInt())
                return
            } else {
                write(((v.toInt() and 0x7F) or 0x80))
                v = v ushr 7
            }
        }
    }

    private fun ByteArrayOutputStream.writeTag(fieldNumber: Int, wireType: Int) {
        writeVarint(((fieldNumber shl 3) or wireType).toLong())
    }

    private fun ByteArrayOutputStream.writeInt32Field(fieldNumber: Int, value: Int) {
        writeTag(fieldNumber, WIRE_VARINT)
        writeVarint(value.toLong())
    }

    private fun ByteArrayOutputStream.writeBoolField(fieldNumber: Int, value: Boolean) {
        writeTag(fieldNumber, WIRE_VARINT)
        writeVarint(if (value) 1L else 0L)
    }

    private fun ByteArrayOutputStream.writeFloatField(fieldNumber: Int, value: Float) {
        writeTag(fieldNumber, WIRE_FIXED32)
        val bits = java.lang.Float.floatToRawIntBits(value)
        write(bits and 0xFF)
        write((bits ushr 8) and 0xFF)
        write((bits ushr 16) and 0xFF)
        write((bits ushr 24) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeBytesField(fieldNumber: Int, payload: ByteArray) {
        writeTag(fieldNumber, WIRE_LEN)
        writeVarint(payload.size.toLong())
        write(payload)
    }

    private fun ByteArrayOutputStream.writeStringField(fieldNumber: Int, text: String) {
        writeBytesField(fieldNumber, text.encodeToByteArray())
    }

    private fun forEachField(
        bytes: ByteArray,
        block: (fieldNumber: Int, wireType: Int, value: Any) -> Unit
    ) {
        var index = 0
        val size = bytes.size

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (index < size) {
                val b = bytes[index++].toInt()
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            return result
        }

        while (index < size) {
            val tag = readVarint().toInt()
            if (tag == 0) break
            val fieldNumber = tag ushr 3
            val wireType = tag and 0x07
            when (wireType) {
                WIRE_VARINT -> {
                    val v = readVarint()
                    block(fieldNumber, wireType, v)
                }
                WIRE_FIXED64 -> {
                    if (index + 8 > size) break
                    val v = ByteBuffer.wrap(bytes, index, 8).order(ByteOrder.LITTLE_ENDIAN).long
                    index += 8
                    block(fieldNumber, wireType, v)
                }
                WIRE_LEN -> {
                    val len = readVarint().toInt()
                    if (len < 0 || index + len > size) break
                    val sub = bytes.copyOfRange(index, index + len)
                    index += len
                    block(fieldNumber, wireType, sub)
                }
                WIRE_FIXED32 -> {
                    if (index + 4 > size) break
                    val f = ByteBuffer.wrap(bytes, index, 4).order(ByteOrder.LITTLE_ENDIAN).float
                    index += 4
                    block(fieldNumber, wireType, f)
                }
                else -> break
            }
        }
    }
}
