package com.tailspin.flashforgeui.auth

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tailspin.flashforgeui.web.BrowserSession
import com.tailspin.flashforgeui.web.clearWebToken
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface SessionScreen {
    data object Starting : SessionScreen
    data object SigningOut : SessionScreen

    data class SignIn(
        val server: ServerAddress,
        val problem: AuthProblem? = null,
        val changingServer: Boolean = false,
        val submitting: Boolean = false,
    ) : SessionScreen

    data class Unavailable(
        val server: ServerAddress,
        val problem: AuthProblem,
    ) : SessionScreen

    data class WebUi(
        val session: BrowserSession,
        val problem: AuthProblem? = null,
    ) : SessionScreen
}

internal class SessionViewModel(application: Application) : AndroidViewModel(application) {
    private val vault = CredentialVault(application)
    private val auth = FlashForgeAuth()
    private var server = ServerAddress.Default
    private var credentials: Credentials? = null
    private var operation: Job? = null
    private var signingOut = false

    var screen: SessionScreen by mutableStateOf(SessionScreen.Starting)
        private set

    init {
        launchOperation {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val address = vault.server()
                    address to runCatching { vault.load(address) }
                }
            }
            saved.getOrNull()?.let { server = it.first }
            clearWebToken(getApplication(), server)
            val stored = saved.getOrNull()?.second
            if (stored?.isSuccess == true) {
                credentials = stored.getOrNull()
                restore()
            } else {
                forget()
                publish(SessionScreen.SignIn(server, AuthProblem.STORAGE))
            }
        }
    }

    fun signIn(target: ServerAddress, password: String, remember: Boolean) {
        val form = screen as? SessionScreen.SignIn ?: return
        if (password.isEmpty()) return
        launchOperation {
            publish(form.copy(problem = null, submitting = true))
            when (val result = auth.login(target, password)) {
                is LoginResult.Authorized -> {
                    val next = Credentials(password.takeIf { remember }, result.token)
                    if (target.origin != server.origin) clearWebToken(getApplication(), server)
                    if (save(target, next)) {
                        server = target
                        credentials = next
                        publish(SessionScreen.WebUi(BrowserSession(server, result.token)))
                    } else {
                        auth.logout(target, result.token)
                        publish(form.copy(problem = AuthProblem.STORAGE))
                    }
                }
                LoginResult.Rejected -> publish(form.copy(problem = AuthProblem.WRONG_PASSWORD))
                is LoginResult.Failed -> publish(form.copy(problem = result.problem))
            }
        }
    }

    fun refresh(reload: Boolean = false, automatic: Boolean = false) {
        when (val current = screen) {
            is SessionScreen.WebUi -> Unit
            is SessionScreen.Unavailable -> {
                if (automatic && current.problem !in listOf(AuthProblem.NETWORK, AuthProblem.SERVER)) return
            }
            else -> return
        }
        launchOperation { restore(reload, automatic) }
    }

    fun changeServer() {
        if (operation?.isActive == true) return
        when (screen) {
            is SessionScreen.WebUi, is SessionScreen.Unavailable ->
                publish(SessionScreen.SignIn(server, changingServer = true))
            else -> Unit
        }
    }

    fun cancelServerChange() {
        val form = screen as? SessionScreen.SignIn ?: return
        if (!form.changingServer) return
        launchOperation {
            publish(SessionScreen.Starting)
            restore()
        }
    }

    fun webProblem(session: BrowserSession, problem: AuthProblem) {
        if ((screen as? SessionScreen.WebUi)?.session !== session) return
        publish(SessionScreen.Unavailable(server, problem))
    }

    fun signOut(session: BrowserSession? = null) {
        if (signingOut) return
        if (session != null && (screen as? SessionScreen.WebUi)?.session !== session) return
        if (screen !is SessionScreen.WebUi && screen !is SessionScreen.Unavailable) return

        val previous = operation
        signingOut = true
        screen = SessionScreen.SigningOut
        operation = viewModelScope.launch {
            previous?.join()
            val token = credentials?.token
            credentials = null
            val localCleared = forget()
            val remote = async { auth.logout(server, token) }
            clearWebToken(getApplication(), server)
            val problem = when {
                !localCleared -> AuthProblem.STORAGE
                !remote.await() -> AuthProblem.LOGOUT_UNCONFIRMED
                else -> null
            }
            signingOut = false
            publish(SessionScreen.SignIn(server, problem))
        }
    }

    private suspend fun restore(reload: Boolean = false, automatic: Boolean = false) {
        val previous = credentials
        when (val result = auth.restore(server, previous)) {
            is RestoreResult.Authorized -> {
                val restored = result.credentials
                credentials = restored
                val oldScreen = screen as? SessionScreen.WebUi
                val reconnecting = oldScreen?.problem == AuthProblem.NETWORK || oldScreen?.problem == AuthProblem.SERVER
                val session = if (!reload && !reconnecting && oldScreen?.session?.token == restored.token) {
                    checkNotNull(oldScreen).session
                } else {
                    BrowserSession(server, checkNotNull(restored.token))
                }
                val needsSave = restored !== previous && restored.password != null
                val problem = when {
                    needsSave && !save(server, restored) -> AuthProblem.STORAGE
                    needsSave -> null
                    else -> oldScreen?.problem?.takeIf { it == AuthProblem.STORAGE }
                }
                publish(SessionScreen.WebUi(session, problem))
            }
            RestoreResult.NeedsPassword, RestoreResult.Rejected -> {
                credentials = null
                val removed = if (previous?.password != null) forget() else true
                if (previous?.token != null) clearWebToken(getApplication(), server)
                val problem = when {
                    !removed -> AuthProblem.STORAGE
                    result == RestoreResult.Rejected -> AuthProblem.WRONG_PASSWORD
                    previous?.token != null -> AuthProblem.SESSION_EXPIRED
                    else -> null
                }
                publish(SessionScreen.SignIn(server, problem))
            }
            is RestoreResult.Failed -> {
                val openPage = screen as? SessionScreen.WebUi
                val transient = result.problem == AuthProblem.NETWORK || result.problem == AuthProblem.SERVER
                if (automatic && transient && openPage != null) {
                    publish(openPage.copy(problem = result.problem))
                } else {
                    publish(SessionScreen.Unavailable(server, result.problem))
                }
            }
        }
    }

    private fun launchOperation(action: suspend () -> Unit) {
        if (signingOut || operation?.isActive == true) return
        operation = viewModelScope.launch(start = CoroutineStart.LAZY) { action() }
        operation?.start()
    }

    private fun publish(value: SessionScreen) {
        if (!signingOut) screen = value
    }

    private suspend fun save(address: ServerAddress, value: Credentials): Boolean =
        withContext(Dispatchers.IO) { runCatching { vault.save(address, value) }.isSuccess }

    private suspend fun forget(): Boolean =
        withContext(Dispatchers.IO) { runCatching { vault.forget() }.isSuccess }
}
