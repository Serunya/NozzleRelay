package com.tailspin.flashforgeui.auth

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FlashForgeLoginTest {
    private val server = ServerAddress.Default

    @Test
    fun firstLoginAlwaysRequestsAPersistentToken() = runBlocking {
        val api = api { request ->
            assertLogin(request)
            response(request, 200, """{"success":true,"token":"new-token"}""")
        }

        assertEquals("new-token", (api.login(server, "test-password") as LoginResult.Authorized).token)
    }

    @Test
    fun expiredOrRevokedSessionIsReplacedWithOneLogin() = runBlocking {
        val paths = mutableListOf<String>()
        val api = api { request ->
            val path = request.url.encodedPath
            paths += path
            if (path == "/api/printer/status") {
                assertEquals("Bearer expired-token", request.header("Authorization"))
                response(request, 401)
            } else {
                assertLogin(request)
                response(request, 200, """{"success":true,"token":"new-token"}""")
            }
        }

        val result = api.restore(server, Credentials("test-password", "expired-token")) as RestoreResult.Authorized
        assertEquals("new-token", result.credentials.token)
        assertEquals(listOf("/api/printer/status", "/api/auth/login"), paths)
    }

    @Test
    fun rememberedPasswordCanRestoreASessionWithoutAToken() = runBlocking {
        var attempts = 0
        val api = api { request ->
            assertLogin(request)
            attempts++
            response(request, 200, """{"success":true,"token":"new-token"}""")
        }

        val result = api.restore(server, Credentials("test-password", null)) as RestoreResult.Authorized
        assertEquals("new-token", result.credentials.token)
        assertEquals(1, attempts)
    }

    @Test
    fun changedPasswordStopsAutomaticLoginAfterARejection() = runBlocking {
        var attempts = 0
        val api = api { request ->
            if (request.url.encodedPath == "/api/auth/login") {
                assertLogin(request)
                attempts++
            }
            response(request, 401)
        }

        assertSame(RestoreResult.Rejected, api.restore(server, Credentials("test-password", "old-token")))
        assertEquals(1, attempts)
    }

    private fun assertLogin(request: Request) {
        assertEquals("POST", request.method)
        assertEquals(server.api("/api/auth/login"), request.url)
        val type = checkNotNull(request.body?.contentType())
        assertEquals("application", type.type)
        assertEquals("json", type.subtype)
        val buffer = Buffer()
        checkNotNull(request.body).writeTo(buffer)
        val json = JSONObject(buffer.readUtf8())
        assertEquals("test-password", json.getString("password"))
        assertTrue(json.getBoolean("rememberMe"))
        assertNull(request.header("Authorization"))
    }

    private fun api(handle: (Request) -> Response): FlashForgeAuth =
        FlashForgeAuth(OkHttpClient.Builder().addInterceptor { handle(it.request()) }.build())

    private fun response(request: Request, code: Int, body: String = ""): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("Test response")
        .body(body.toResponseBody())
        .build()
}
