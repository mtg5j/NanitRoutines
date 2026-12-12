package com.droid.nanitroutines.data.nanit

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.droid.nanitroutines.domain.model.NanitBabyDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NanitAuthCoalescingTest {

    private lateinit var server: MockWebServer
    private lateinit var authApi: NanitAuthApi
    private lateinit var tokenStore: TokenStore

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        authApi = NanitAuthApi(
            baseUrl = server.url("/").toString().trimEnd('/')
        )
        val context = ApplicationProvider.getApplicationContext<Context>()
        tokenStore = TokenStore(context)
        tokenStore.clearAuth()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `concurrent forceRefresh calls with same failedToken coalesce into one refresh request`() = runBlocking {
        tokenStore.saveSelectedDevice(
            NanitBabyDevice(
                babyUid = "baby-1",
                babyName = "Kip",
                cameraUid = "cam-1",
                speakerUid = "spk-1"
            )
        )
        tokenStore.saveTokens(
            newAccessToken = "expired-tok",
            newRefreshToken = "initial-refresh",
            nowMillis = System.currentTimeMillis() - 50 * 60 * 1000L
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(150, TimeUnit.MILLISECONDS)
                .setBody("""{"access_token":"fresh-access-1","refresh_token":"fresh-refresh-1"}""")
        )

        val d1 = async(Dispatchers.IO) {
            authApi.ensureValidAccessToken(
                tokenStore = tokenStore,
                forceRefresh = true,
                failedToken = "expired-tok"
            )
        }
        val d2 = async(Dispatchers.IO) {
            authApi.ensureValidAccessToken(
                tokenStore = tokenStore,
                forceRefresh = true,
                failedToken = "expired-tok"
            )
        }

        val r1 = d1.await()
        val r2 = d2.await()

        assertTrue(r1.isSuccess)
        assertTrue(r2.isSuccess)
        assertEquals("fresh-access-1", r1.getOrThrow())
        assertEquals("fresh-access-1", r2.getOrThrow())
        assertEquals(1, server.requestCount)
        assertEquals("/tokens/refresh", server.takeRequest().path)
        assertEquals("fresh-refresh-1", tokenStore.refreshToken)
    }
}
