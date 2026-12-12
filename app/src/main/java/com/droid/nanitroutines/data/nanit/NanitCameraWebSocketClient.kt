package com.droid.nanitroutines.data.nanit

import com.droid.nanitroutines.domain.model.NurseryTelemetry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class NanitCameraWebSocketClient(
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val wsBaseUrl: String = "wss://api.nanit.com",
    private val tokenStore: TokenStore? = null,
    private val authApi: NanitAuthApi? = null,
    private val settingsAckTimeoutMs: Long = 8000L,
    private val controlAckTimeoutMs: Long = 3500L
) : CameraController {

    private val requestIdCounter = AtomicInteger(Random.nextInt(10_000, 50_000))

    private class HttpUnauthorizedException(val code: Int, message: String) : IllegalStateException(message)

    private suspend fun resolveValidToken(passedToken: String, forceRefresh: Boolean = false): String {
        if (tokenStore != null && authApi != null) {
            val refreshed = authApi.ensureValidAccessToken(tokenStore, forceRefresh = forceRefresh)
            if (refreshed.isSuccess) {
                return refreshed.getOrThrow()
            }
        }
        return passedToken
    }

    override suspend fun applyCameraRoutine(
        accessToken: String,
        cameraUid: String,
        sleepMode: Boolean,
        nightLightOn: Boolean
    ): Result<String> = withContext(Dispatchers.IO) {
        if (cameraUid.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Camera UID is empty — check Settings"))
        }
        val activeToken = resolveValidToken(accessToken, forceRefresh = false)
        if (activeToken.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Sign in to Nanit in Settings to control camera"))
        }

        val firstAttempt = executeCameraRoutineOnce(activeToken, cameraUid, sleepMode, nightLightOn)
        if (firstAttempt.isFailure && firstAttempt.exceptionOrNull() is HttpUnauthorizedException &&
            tokenStore != null && authApi != null
        ) {
            // Token rejected with 401/403 — force-refresh token once and retry automatically
            val freshToken = authApi.ensureValidAccessToken(
                tokenStore,
                forceRefresh = true,
                failedToken = activeToken
            ).getOrNull()
            if (!freshToken.isNullOrBlank()) {
                return@withContext executeCameraRoutineOnce(freshToken, cameraUid, sleepMode, nightLightOn)
            }
        }
        firstAttempt
    }

    private suspend fun executeCameraRoutineOnce(
        token: String,
        cameraUid: String,
        sleepMode: Boolean,
        nightLightOn: Boolean
    ): Result<String> = runCatching {
        val putSettingsReqId = requestIdCounter.incrementAndGet()
        val putControlReqId = requestIdCounter.incrementAndGet()
        val settingsAck = CompletableDeferred<DecodedCameraFrame>()
        val controlAck = CompletableDeferred<DecodedCameraFrame>()

        val modeDesc = if (sleepMode) "Standby (OFF)" else "Awake (ON)"
        val lightDesc = if (nightLightOn) "Nightlight ON" else "Nightlight OFF"

        val request = Request.Builder()
            .url("$wsBaseUrl/focus/cameras/$cameraUid/user_connect")
            .header("Authorization", "Bearer $token")
            .build()

        val ws = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val settingsBytes = NanitProtoCodec.encodeCameraPutSettings(
                    requestId = putSettingsReqId,
                    sleepMode = sleepMode
                )
                webSocket.send(settingsBytes.toByteString())
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val decoded = NanitProtoCodec.decodeCameraFrame(bytes.toByteArray())
                if (decoded.messageType == NanitProtoCodec.CAM_MSG_RESPONSE) {
                    if (decoded.requestId == putSettingsReqId &&
                        (decoded.requestType == null || decoded.requestType == NanitProtoCodec.CAM_REQ_PUT_SETTINGS)
                    ) {
                        if (!settingsAck.isCompleted) {
                            settingsAck.complete(decoded)
                        }
                    } else if (decoded.requestId == putControlReqId &&
                        (decoded.requestType == null || decoded.requestType == NanitProtoCodec.CAM_REQ_PUT_CONTROL)
                    ) {
                        if (!controlAck.isCompleted) {
                            controlAck.complete(decoded)
                        }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                val ex = IllegalStateException("Camera WebSocket closing before confirming command (code $code)")
                if (!settingsAck.isCompleted) settingsAck.completeExceptionally(ex)
                if (!controlAck.isCompleted) controlAck.completeExceptionally(ex)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val ex = IllegalStateException("Camera WebSocket closed before confirming command (code $code)")
                if (!settingsAck.isCompleted) settingsAck.completeExceptionally(ex)
                if (!controlAck.isCompleted) controlAck.completeExceptionally(ex)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                val ex = if (code == 401 || code == 403) {
                    HttpUnauthorizedException(code, "Camera auth expired (HTTP $code)")
                } else {
                    t
                }
                if (!settingsAck.isCompleted) settingsAck.completeExceptionally(ex)
                if (!controlAck.isCompleted) controlAck.completeExceptionally(ex)
            }
        })

        try {
            val sAck = withTimeoutOrNull(settingsAckTimeoutMs) { settingsAck.await() }
                ?: throw IllegalStateException("Camera did not confirm $modeDesc (timed out)")
            if (sAck.statusCode != null && sAck.statusCode !in 200..299) {
                throw IllegalStateException("Camera returned status ${sAck.statusCode}: ${sAck.statusMessage}")
            }

            val controlBytes = NanitProtoCodec.encodeCameraPutControl(
                requestId = putControlReqId,
                nightLightOn = nightLightOn
            )
            ws.send(controlBytes.toByteString())

            val cAck = withTimeoutOrNull(controlAckTimeoutMs) { controlAck.await() }
            if (cAck != null && cAck.statusCode != null && cAck.statusCode !in 200..299) {
                throw IllegalStateException("Camera nightlight returned status ${cAck.statusCode}: ${cAck.statusMessage}")
            }
            if (cAck == null && nightLightOn) {
                throw IllegalStateException("Camera did not confirm Nightlight ON (timed out)")
            }

            if (cAck != null) {
                "Camera -> $modeDesc • $lightDesc"
            } else {
                "Camera -> $modeDesc"
            }
        } finally {
            ws.close(1000, "Routine complete")
        }
    }

    override suspend fun fetchCameraTelemetry(
        accessToken: String,
        cameraUid: String
    ): Result<NurseryTelemetry> = withContext(Dispatchers.IO) {
        val activeToken = resolveValidToken(accessToken, forceRefresh = false)
        if (cameraUid.isBlank() || activeToken.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Missing camera credentials"))
        }

        val firstAttempt = fetchCameraTelemetryOnce(activeToken, cameraUid)
        if (firstAttempt.isFailure && firstAttempt.exceptionOrNull() is HttpUnauthorizedException &&
            tokenStore != null && authApi != null
        ) {
            val freshToken = authApi.ensureValidAccessToken(
                tokenStore,
                forceRefresh = true,
                failedToken = activeToken
            ).getOrNull()
            if (!freshToken.isNullOrBlank()) {
                return@withContext fetchCameraTelemetryOnce(freshToken, cameraUid)
            }
        }
        firstAttempt
    }

    private suspend fun fetchCameraTelemetryOnce(
        token: String,
        cameraUid: String
    ): Result<NurseryTelemetry> = runCatching {
        val getSettingsId = requestIdCounter.incrementAndGet()
        val getSensorsId = requestIdCounter.incrementAndGet()
        val getControlId = requestIdCounter.incrementAndGet()
        val settingsDeferred = CompletableDeferred<DecodedCameraFrame>()
        val sensorsDeferred = CompletableDeferred<DecodedCameraFrame>()
        val controlDeferred = CompletableDeferred<DecodedCameraFrame>()

        val request = Request.Builder()
            .url("$wsBaseUrl/focus/cameras/$cameraUid/user_connect")
            .header("Authorization", "Bearer $token")
            .build()

        val ws = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(NanitProtoCodec.encodeCameraGetSettings(getSettingsId).toByteString())
                webSocket.send(NanitProtoCodec.encodeCameraGetSensorData(getSensorsId).toByteString())
                webSocket.send(NanitProtoCodec.encodeCameraGetControl(getControlId).toByteString())
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val frame = NanitProtoCodec.decodeCameraFrame(bytes.toByteArray())
                if (frame.sleepMode != null && !settingsDeferred.isCompleted) {
                    settingsDeferred.complete(frame)
                }
                if ((frame.temperatureMilli != null || frame.humidityMilli != null) && !sensorsDeferred.isCompleted) {
                    sensorsDeferred.complete(frame)
                }
                if (frame.nightLightOn != null && !controlDeferred.isCompleted) {
                    controlDeferred.complete(frame)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val ex = IllegalStateException("Camera WebSocket closed during telemetry read (code $code)")
                if (!settingsDeferred.isCompleted) settingsDeferred.completeExceptionally(ex)
                if (!sensorsDeferred.isCompleted) sensorsDeferred.completeExceptionally(ex)
                if (!controlDeferred.isCompleted) controlDeferred.completeExceptionally(ex)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                val ex = if (code == 401 || code == 403) {
                    HttpUnauthorizedException(code, "Camera auth expired (HTTP $code)")
                } else {
                    t
                }
                if (!settingsDeferred.isCompleted) settingsDeferred.completeExceptionally(ex)
                if (!sensorsDeferred.isCompleted) sensorsDeferred.completeExceptionally(ex)
                if (!controlDeferred.isCompleted) controlDeferred.completeExceptionally(ex)
            }
        })

        try {
            val settingsFrame = withTimeoutOrNull(5000L) { settingsDeferred.await() }
            val sensorFrame = runCatching {
                withTimeoutOrNull(3000L) { sensorsDeferred.await() }
            }.getOrElse { if (it is HttpUnauthorizedException) throw it else null }
            val controlFrame = runCatching {
                withTimeoutOrNull(2000L) { controlDeferred.await() }
            }.getOrElse { if (it is HttpUnauthorizedException) throw it else null }
            NurseryTelemetry(
                cameraAwake = settingsFrame?.sleepMode?.not(),
                cameraNightLightOn = controlFrame?.nightLightOn ?: settingsFrame?.nightLightOn,
                temperatureCelsius = sensorFrame?.temperatureMilli?.let { it / 1000f },
                humidityPercent = sensorFrame?.humidityMilli?.let { it / 1000f },
                lastUpdatedMillis = System.currentTimeMillis()
            )
        } finally {
            ws.close(1000, "Telemetry read complete")
        }
    }
}
