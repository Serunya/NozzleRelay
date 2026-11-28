package com.tailspin.flashforgeui

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.tailspin.flashforgeui.auth.AuthProblem
import com.tailspin.flashforgeui.auth.ServerAddress
import com.tailspin.flashforgeui.auth.SessionScreen
import com.tailspin.flashforgeui.auth.SessionViewModel
import com.tailspin.flashforgeui.ui.theme.FlashForgeUiTheme
import com.tailspin.flashforgeui.web.FlashForgeWebView
import com.tailspin.flashforgeui.web.WebUiColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val session: SessionViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            navigationBarStyle = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT,
            ),
        )
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    session.refresh(automatic = true)
                    delay(30_000)
                }
            }
        }
        setContent {
            FlashForgeUiTheme {
                val screen = session.screen
                val browser = (screen as? SessionScreen.WebUi)?.session
                var webColors by remember(browser) { mutableStateOf(WebUiColors.Default) }
                val background = if (browser != null) Color(webColors.background) else MaterialTheme.colorScheme.background
                val statusBar = if (browser != null) Color(webColors.header) else background
                SideEffect {
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = statusBar.luminance() > 0.179f
                        isAppearanceLightNavigationBars = background.luminance() > 0.179f
                    }
                }
                Box(Modifier.fillMaxSize().background(background)) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .windowInsetsTopHeight(WindowInsets.statusBars.union(WindowInsets.displayCutout))
                            .background(statusBar),
                    )
                    SessionContent(
                        model = session,
                        screen = screen,
                        onWebColors = { webColors = it },
                        onClose = { finish() },
                        modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
                    )
                }
            }
        }
    }
}

@Composable
private fun SessionContent(
    model: SessionViewModel,
    screen: SessionScreen,
    onWebColors: (WebUiColors) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier,
) {
    when (screen) {
        SessionScreen.Starting -> Progress(R.string.checking_session, modifier)
        SessionScreen.SigningOut -> Progress(R.string.signing_out, modifier)
        is SessionScreen.SignIn -> SignInForm(screen, model::signIn, model::cancelServerChange, modifier)
        is SessionScreen.Unavailable -> UnavailableScreen(
            screen = screen,
            onRetry = { model.refresh(reload = true) },
            onChangeServer = model::changeServer,
            onSignOut = { model.signOut() },
            modifier = modifier,
        )
        is SessionScreen.WebUi -> WebUiScreen(
            screen = screen,
            model = model,
            onWebColors = onWebColors,
            onClose = onClose,
            modifier = modifier,
        )
    }
}

@Composable
private fun Progress(message: Int, modifier: Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            CircularProgressIndicator()
            Text(stringResource(message))
        }
    }
}

@Composable
private fun SignInForm(
    screen: SessionScreen.SignIn,
    onSignIn: (ServerAddress, String, Boolean) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier,
) {
    var address by remember(screen.server) { mutableStateOf(screen.server.page.toString()) }
    var password by remember(screen.server) { mutableStateOf("") }
    var rememberPassword by remember(screen.server) { mutableStateOf(false) }
    var invalidAddress by remember { mutableStateOf(false) }
    var confirmation by remember { mutableStateOf<ServerAddress?>(null) }

    fun submit(target: ServerAddress) {
        onSignIn(target, password, rememberPassword)
        password = ""
    }

    fun checkAddress() {
        if (screen.submitting || password.isEmpty()) return
        val target = ServerAddress.parse(address)
        when {
            target == null -> invalidAddress = true
            target != screen.server -> confirmation = target
            else -> submit(target)
        }
    }

    BackHandler(enabled = screen.changingServer && !screen.submitting, onBack = onCancel)
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier
                .widthIn(max = 460.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                stringResource(if (screen.changingServer) R.string.change_server else R.string.sign_in_title),
                style = MaterialTheme.typography.headlineMedium,
            )
            OutlinedTextField(
                value = address,
                onValueChange = {
                    address = it
                    invalidAddress = false
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = !screen.submitting,
                singleLine = true,
                isError = invalidAddress,
                label = { Text(stringResource(R.string.server_url)) },
                supportingText = if (invalidAddress) {
                    { Text(stringResource(R.string.invalid_server_url)) }
                } else {
                    null
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
            )
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = !screen.submitting,
                singleLine = true,
                label = { Text(stringResource(R.string.password)) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { checkAddress() }),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = rememberPassword,
                    onCheckedChange = { rememberPassword = it },
                    enabled = !screen.submitting,
                )
                Text(stringResource(R.string.remember_credentials))
            }
            screen.problem?.let { ProblemText(it) }
            Button(
                onClick = { checkAddress() },
                enabled = !screen.submitting && password.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(if (screen.submitting) R.string.signing_in else R.string.sign_in))
            }
            if (screen.changingServer) {
                TextButton(onClick = onCancel, enabled = !screen.submitting) {
                    Text(stringResource(R.string.cancel))
                }
            }
        }
    }

    confirmation?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text(stringResource(R.string.confirm_server)) },
            text = { Text(stringResource(R.string.confirm_server_message, target.page.toString())) },
            confirmButton = {
                TextButton(onClick = {
                    confirmation = null
                    submit(target)
                }) {
                    Text(stringResource(R.string.connect))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmation = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
internal fun UnavailableScreen(
    screen: SessionScreen.Unavailable,
    onRetry: () -> Unit,
    onChangeServer: () -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier,
) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier
                .widthIn(max = 460.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.connection_title), style = MaterialTheme.typography.headlineMedium)
            Text(screen.server.origin)
            ProblemText(screen.problem)
            Button(onClick = onRetry) {
                Text(stringResource(R.string.retry))
            }
            TextButton(onClick = onChangeServer) {
                Text(stringResource(R.string.change_server))
            }
            TextButton(onClick = onSignOut) {
                Text(stringResource(R.string.sign_out))
            }
        }
    }
}

@Composable
private fun WebUiScreen(
    screen: SessionScreen.WebUi,
    model: SessionViewModel,
    onWebColors: (WebUiColors) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier,
) {
    var showActions by remember { mutableStateOf(false) }

    BackHandler { showActions = true }
    key(screen.session) {
        AndroidView(
            modifier = modifier.fillMaxSize(),
            factory = { context ->
                FlashForgeWebView(
                    context = context,
                    session = screen.session,
                    onProblem = { model.webProblem(screen.session, it) },
                    onLogout = { model.signOut(screen.session) },
                    onColors = onWebColors,
                )
            },
            onRelease = { it.release() },
        )
    }
    if (showActions) {
        AlertDialog(
            onDismissRequest = { showActions = false },
            title = { Text(stringResource(R.string.connection_menu)) },
            text = {
                Column {
                    screen.problem?.let { ProblemText(it) }
                    TextButton(onClick = {
                        showActions = false
                        model.refresh(reload = true)
                    }) { Text(stringResource(R.string.refresh)) }
                    TextButton(onClick = {
                        showActions = false
                        model.changeServer()
                    }) { Text(stringResource(R.string.change_server)) }
                    TextButton(onClick = {
                        showActions = false
                        model.signOut()
                    }) { Text(stringResource(R.string.sign_out)) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showActions = false
                    onClose()
                }) { Text(stringResource(R.string.close_app)) }
            },
            dismissButton = {
                TextButton(onClick = { showActions = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun ProblemText(problem: AuthProblem, modifier: Modifier = Modifier) {
    val message = when (problem) {
        AuthProblem.NETWORK -> R.string.network_problem
        AuthProblem.SERVER -> R.string.server_problem
        AuthProblem.RESPONSE -> R.string.response_problem
        AuthProblem.RATE_LIMITED -> R.string.rate_limited
        AuthProblem.STORAGE -> R.string.storage_problem
        AuthProblem.WEB_VIEW -> R.string.web_view_problem
        AuthProblem.LOGOUT_UNCONFIRMED -> R.string.logout_unconfirmed
        AuthProblem.WRONG_PASSWORD -> R.string.wrong_password
        AuthProblem.SESSION_EXPIRED -> R.string.session_expired
    }
    Text(
        stringResource(message),
        modifier,
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
    )
}
