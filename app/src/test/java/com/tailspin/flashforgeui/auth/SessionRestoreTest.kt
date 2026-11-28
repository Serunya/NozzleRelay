package com.tailspin.flashforgeui.auth

import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionRestoreTest {
    @Test
    fun apiUsesOriginAndIgnoresTheWebUiPagePath() {
        val address = checkNotNull(ServerAddress.parse("https://printer.example:443/ui/?ip=10.0.0.1#status"))
        assertEquals("https://printer.example", address.origin)
        assertEquals("/ui/", address.page.encodedPath)
        assertEquals("https://printer.example/api/printer/status", address.api("/api/printer/status").toString())
        assertTrue(address.matchesOrigin("https://printer.example:443/another-page"))
        assertEquals(false, address.matchesOrigin("http://printer.example/"))
        assertEquals(false, address.matchesOrigin("https://printer.example:8443/"))
        assertEquals(false, address.matchesOrigin("https://printer.example.other/"))
        assertNull(ServerAddress.parse("https://printer.example@other.example/"))
    }

    @Test
    fun validTokenIsReusedOnRelaunch() = runBlocking {
        assertReusesToken(200)
    }

    @Test
    fun printerUnavailable503DoesNotTriggerRelogin() = runBlocking {
        assertReusesToken(503)
    }

    @Test
    fun missingTokenAndPasswordRequiresManualLoginWithoutNetwork() = runBlocking {
        val server = ServerAddress.Default
        val api = FlashForgeAuth(OkHttpClient.Builder().addInterceptor { error("Unexpected request") }.build())

        assertSame(RestoreResult.NeedsPassword, api.restore(server, null))
    }

    @Test
    fun expiredTokenWithoutRememberedPasswordRequiresManualLogin() = runBlocking {
        val server = ServerAddress.Default
        val api = FlashForgeAuth(OkHttpClient.Builder().addInterceptor {
            assertEquals("/api/printer/status", it.request().url.encodedPath)
            response(it.request(), 401)
        }.build())

        assertSame(RestoreResult.NeedsPassword, api.restore(server, Credentials(null, "token")))
    }

    @Test
    fun vpnFailureLeavesTheSessionAvailableForRetry() = runBlocking {
        val server = ServerAddress.Default
        val credentials = Credentials("password", "token")
        var requests = 0
        val api = FlashForgeAuth(OkHttpClient.Builder().addInterceptor {
            assertEquals("/api/printer/status", it.request().url.encodedPath)
            if (++requests == 1) throw IOException()
            response(it.request(), 200)
        }.build())

        assertEquals(AuthProblem.NETWORK, (api.restore(server, credentials) as RestoreResult.Failed).problem)
        assertSame(credentials, (api.restore(server, credentials) as RestoreResult.Authorized).credentials)
        assertEquals(2, requests)
    }

    @Test
    fun logoutSendsOnePostWithBearerToConfiguredOrigin() = runBlocking {
        val server = ServerAddress.Default
        var requests = 0
        val api = FlashForgeAuth(OkHttpClient.Builder().addInterceptor {
            val request = it.request()
            assertEquals("POST", request.method)
            assertEquals(server.api("/api/auth/logout"), request.url)
            assertEquals("Bearer token", request.header("Authorization"))
            requests++
            response(request, 200)
        }.build())

        assertTrue(api.logout(server, "token"))
        assertEquals(1, requests)
    }

    private suspend fun assertReusesToken(code: Int) {
        val server = ServerAddress.Default
        val credentials = Credentials("password", "token")
        var requests = 0
        val api = FlashForgeAuth(OkHttpClient.Builder().addInterceptor {
            val request = it.request()
            assertEquals("GET", request.method)
            assertEquals(server.api("/api/printer/status"), request.url)
            assertEquals("Bearer token", request.header("Authorization"))
            requests++
            response(request, code)
        }.build())

        assertSame(credentials, (api.restore(server, credentials) as RestoreResult.Authorized).credentials)
        assertEquals(1, requests)
    }

    private fun response(request: Request, code: Int): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("Test response")
        .body("".toResponseBody())
        .build()
}
