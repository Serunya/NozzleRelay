package com.tailspin.flashforgeui.auth

import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject

@ConsistentCopyVisibility
internal data class ServerAddress private constructor(val page: HttpUrl) {
    val origin: String = page.newBuilder()
        .encodedPath("/")
        .query(null)
        .fragment(null)
        .build()
        .toString()
        .removeSuffix("/")

    fun api(path: String): HttpUrl = "$origin$path".toHttpUrl()

    fun matchesOrigin(url: String): Boolean = parse(url)?.origin == origin

    companion object {
        val Default = ServerAddress("http://10.8.1.0:3000".toHttpUrl())

        fun parse(value: String): ServerAddress? {
            val input = value.trim()
            val authority = runCatching { URI(input).rawAuthority }.getOrNull() ?: return null
            if ('@' in authority) return null
            return input.toHttpUrlOrNull()?.let(::ServerAddress)
        }
    }
}

internal class Credentials(val password: String?, val token: String?)

internal enum class AuthProblem {
    NETWORK,
    SERVER,
    RESPONSE,
    RATE_LIMITED,
    STORAGE,
    WEB_VIEW,
    LOGOUT_UNCONFIRMED,
    WRONG_PASSWORD,
    SESSION_EXPIRED,
}

internal sealed interface LoginResult {
    class Authorized(val token: String) : LoginResult
    data object Rejected : LoginResult
    class Failed(val problem: AuthProblem) : LoginResult
}

internal sealed interface TokenCheck {
    data object Valid : TokenCheck
    data object Expired : TokenCheck
    class Failed(val problem: AuthProblem) : TokenCheck
}

internal sealed interface RestoreResult {
    class Authorized(val credentials: Credentials) : RestoreResult
    data object NeedsPassword : RestoreResult
    data object Rejected : RestoreResult
    class Failed(val problem: AuthProblem) : RestoreResult
}

internal class FlashForgeAuth(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(8, TimeUnit.SECONDS)
        .build(),
) {
    suspend fun login(server: ServerAddress, password: String): LoginResult {
        val json = JSONObject().put("password", password).put("rememberMe", true)
        val request = request(server, "/api/auth/login")
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return call<LoginResult>(request, LoginResult.Failed(AuthProblem.NETWORK)) { response ->
            when {
                response.code == 401 -> LoginResult.Rejected
                !response.isSuccessful -> LoginResult.Failed(problemFor(response.code))
                else -> {
                    val body = try {
                        JSONObject(response.peekBody(8192).string())
                    } catch (_: JSONException) {
                        return@call LoginResult.Failed(AuthProblem.RESPONSE)
                    }
                    val token = body.opt("token") as? String
                    if (body.optBoolean("success") && isUsableToken(token)) {
                        LoginResult.Authorized(checkNotNull(token))
                    } else {
                        LoginResult.Failed(AuthProblem.RESPONSE)
                    }
                }
            }
        }
    }

    suspend fun checkToken(server: ServerAddress, token: String): TokenCheck {
        val request = request(server, "/api/printer/status").bearer(token).build()
        return call<TokenCheck>(request, TokenCheck.Failed(AuthProblem.NETWORK)) { response ->
            when {
                response.isSuccessful || response.code == 503 -> TokenCheck.Valid
                response.code == 401 -> TokenCheck.Expired
                else -> TokenCheck.Failed(problemFor(response.code))
            }
        }
    }

    suspend fun restore(server: ServerAddress, credentials: Credentials?): RestoreResult {
        val token = credentials?.token
        if (token != null) {
            when (val result = checkToken(server, token)) {
                TokenCheck.Valid -> return RestoreResult.Authorized(credentials)
                TokenCheck.Expired -> Unit
                is TokenCheck.Failed -> return RestoreResult.Failed(result.problem)
            }
        }
        val password = credentials?.password ?: return RestoreResult.NeedsPassword
        return when (val result = login(server, password)) {
            is LoginResult.Authorized -> RestoreResult.Authorized(Credentials(password, result.token))
            LoginResult.Rejected -> RestoreResult.Rejected
            is LoginResult.Failed -> RestoreResult.Failed(result.problem)
        }
    }

    suspend fun logout(server: ServerAddress, token: String?): Boolean {
        val request = request(server, "/api/auth/logout")
            .post(ByteArray(0).toRequestBody())
        if (token != null) request.bearer(token)
        return call(request.build(), false) { it.isSuccessful || it.code == 401 }
    }

    private suspend fun <T> call(request: Request, offline: T, read: (Response) -> T): T =
        withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use(read)
            } catch (_: IOException) {
                offline
            }
        }

    private fun request(server: ServerAddress, path: String): Request.Builder = Request.Builder()
        .url(server.api(path))
        .cacheControl(CacheControl.Builder().noCache().noStore().build())

    private fun Request.Builder.bearer(token: String): Request.Builder =
        header("Authorization", "Bearer $token")

    private fun problemFor(code: Int): AuthProblem = when (code) {
        429 -> AuthProblem.RATE_LIMITED
        in 500..599 -> AuthProblem.SERVER
        else -> AuthProblem.RESPONSE
    }
}

internal fun isUsableToken(token: String?): Boolean =
    !token.isNullOrEmpty() && token.all { it.code in 0x21..0x7e }
