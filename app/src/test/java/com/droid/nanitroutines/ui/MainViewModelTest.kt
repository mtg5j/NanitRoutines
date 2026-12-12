package com.droid.nanitroutines.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.droid.nanitroutines.data.lights.BabyDaybookLauncher
import com.droid.nanitroutines.data.lights.SmartLightController
import com.droid.nanitroutines.data.nanit.CameraController
import com.droid.nanitroutines.data.nanit.NanitAuthApi
import com.droid.nanitroutines.data.nanit.SoundLightController
import com.droid.nanitroutines.data.nanit.SoundLightSettingsPayload
import com.droid.nanitroutines.data.nanit.TokenStore
import com.droid.nanitroutines.domain.model.LightIntegrationMode
import com.droid.nanitroutines.domain.model.NanitBabyDevice
import com.droid.nanitroutines.domain.model.NurseryTelemetry
import com.droid.nanitroutines.domain.model.RoutineType
import com.droid.nanitroutines.domain.usecase.ExecuteRoutineUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `runRoutine does not optimistically mark cameraAwake true when camera step fails`() = runTest(testDispatcher) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tokenStore = TokenStore(context)
        tokenStore.clearAuth()
        tokenStore.saveTokens(
            newAccessToken = "valid-access-tok",
            newRefreshToken = "valid-refresh-tok",
            nowMillis = System.currentTimeMillis()
        )
        tokenStore.saveSelectedDevice(
            NanitBabyDevice(
                babyUid = "baby-1",
                babyName = "Kip",
                cameraUid = "cam-1",
                speakerUid = "spk-1"
            )
        )

        val failingCamera = object : CameraController {
            override suspend fun applyCameraRoutine(
                accessToken: String,
                cameraUid: String,
                sleepMode: Boolean,
                nightLightOn: Boolean
            ): Result<String> = Result.failure(IllegalStateException("Camera timed out"))

            override suspend fun fetchCameraTelemetry(
                accessToken: String,
                cameraUid: String
            ): Result<NurseryTelemetry> = Result.success(NurseryTelemetry())
        }

        val workingSoundLight = object : SoundLightController {
            override suspend fun applySoundLightRoutine(
                accessToken: String,
                speakerUid: String,
                lanIp: String,
                payload: SoundLightSettingsPayload
            ): Result<String> = Result.success("Sound + Light -> ON")

            override suspend fun fetchSoundLightTelemetry(
                accessToken: String,
                speakerUid: String,
                lanIp: String
            ): Result<NurseryTelemetry> = Result.success(NurseryTelemetry())
        }

        val workingLights = object : SmartLightController {
            override suspend fun triggerSmartLights(
                mode: LightIntegrationMode,
                turnOn: Boolean,
                commandPhrase: String,
                webhookUrl: String
            ): Result<String> = Result.success("Lights toggled")
        }

        val fakeDaybook = object : BabyDaybookLauncher {
            override fun isBabyDaybookInstalled(): Boolean = true
            override fun openBabyDaybookSleepPage(): Result<String> = Result.success("Opened")
        }

        val useCase = ExecuteRoutineUseCase(
            cameraController = failingCamera,
            soundLightController = workingSoundLight,
            smartLightController = workingLights,
            babyDaybookLauncher = fakeDaybook
        )

        val viewModel = MainViewModel(
            tokenStore = tokenStore,
            authApi = NanitAuthApi(),
            cameraController = failingCamera,
            soundLightController = workingSoundLight,
            smartLightController = workingLights,
            babyDaybookLauncher = fakeDaybook,
            executeRoutineUseCase = useCase
        )

        viewModel.runRoutine(RoutineType.NAPTIME)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertNotNull(state.lastExecutionReport)
        assertFalse(state.lastExecutionReport!!.overallSuccess)
        assertNull("cameraAwake must remain null when camera command failed", state.telemetry.cameraAwake)
        assertEquals(true, state.telemetry.soundLightOn)
        assertTrue(state.statusBanner.contains("Check step details"))
    }
}
