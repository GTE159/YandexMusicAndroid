package com.flow.yandexmusic.data.auth

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.URLDecoder

class DeviceAuthClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: DeviceAuthClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = DeviceAuthClient(
            okHttpClient = OkHttpClient(),
            baseUrlOverride = server.url("/").toString()
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun requestDeviceCode_sendsMinimalScopeFirst_andReturnsTrueFlag() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                        "device_code": "dev-123",
                        "user_code": "ABCD-1234",
                        "verification_url": "https://ya.ru/device",
                        "interval": 5,
                        "expires_in": 300
                    }
                    """.trimIndent()
                )
        )

        val response = client.requestDeviceCode(
            deviceId = "device-id-0001",
            deviceName = "flow~ (Android)",
            preferMinimalScope = true
        )

        assertEquals("dev-123", response.deviceCode)
        assertEquals("ABCD-1234", response.userCode)
        assertEquals("https://ya.ru/device", response.verificationUrl)
        assertEquals(5, response.sanitizedIntervalSec)
        assertEquals(300, response.sanitizedExpiresInSec)
        assertTrue(response.usedMinimalScope)

        val req = server.takeRequest()
        assertEquals("/device/code", req.path)
        assertEquals("POST", req.method)
        val decodedBody = URLDecoder.decode(req.body.readUtf8(), "UTF-8")
        assertTrue(decodedBody.contains("scope=music:content music:read music:write"))
    }

    @Test
    fun requestDeviceCode_fallsBackWithoutScopeOnInvalidScope() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":"invalid_scope","error_description":"Not allowed"}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                        "device_code": "dev-fallback",
                        "user_code": "WXYZ-5678",
                        "verification_url": "https://ya.ru/device",
                        "interval": 6,
                        "expires_in": 600
                    }
                    """.trimIndent()
                )
        )

        val response = client.requestDeviceCode(
            deviceId = "device-id-0002",
            deviceName = "flow~ (Android)",
            preferMinimalScope = true
        )

        assertEquals("dev-fallback", response.deviceCode)
        assertFalse(response.usedMinimalScope)
        assertEquals(2, server.requestCount)

        val firstBody = URLDecoder.decode(server.takeRequest().body.readUtf8(), "UTF-8")
        val secondBody = URLDecoder.decode(server.takeRequest().body.readUtf8(), "UTF-8")
        assertTrue(firstBody.contains("scope="))
        assertFalse(secondBody.contains("scope="))
    }

    @Test
    fun pollDeviceToken_handlesPendingSlowDownAndAuthorized() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"authorization_pending"}"""))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"slow_down"}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"y0_device_token_ok","token_type":"bearer","expires_in":31536000}"""
            )
        )

        assertEquals(YMDevicePollResult.Pending, client.pollDeviceToken("dev-123"))
        assertEquals(YMDevicePollResult.SlowDown, client.pollDeviceToken("dev-123"))
        val auth = client.pollDeviceToken("dev-123")
        assertTrue(auth is YMDevicePollResult.Authorized)
        assertEquals("y0_device_token_ok", (auth as YMDevicePollResult.Authorized).token.accessToken)
    }

    @Test
    fun pollDeviceToken_handlesExpiredAndDenied() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"expired_token"}"""))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"access_denied"}"""))

        assertEquals(YMDevicePollResult.Expired, client.pollDeviceToken("dev-exp"))
        assertEquals(YMDevicePollResult.Denied, client.pollDeviceToken("dev-den"))
    }
}
