package com.tailspin.flashforgeui.web

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewFeature
import com.tailspin.flashforgeui.auth.ServerAddress
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WebViewTokenInstrumentedTest {
    @Test
    fun tokenIsAvailableToFirstScriptWithDocumentStart() {
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
        verifyBootstrap(legacy = false)
    }

    @Test
    fun tokenIsAvailableToFirstScriptWithLegacyBootstrap() {
        verifyBootstrap(legacy = true)
    }

    private fun verifyBootstrap(legacy: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { listener ->
            val server = checkNotNull(ServerAddress.parse("http://127.0.0.1:${listener.localPort}"))
            val results = LinkedBlockingQueue<String>()
            val host = thread(name = "flashforge-test-web", isDaemon = true) {
                try {
                    while (!listener.isClosed) {
                        listener.accept().use { socket ->
                            try {
                                serve(socket, results)
                            } catch (_: IOException) {
                                // The browser may abandon speculative sockets.
                            }
                        }
                    }
                } catch (_: IOException) {
                    // Closing the fixture unblocks accept().
                }
            }
            var view: FlashForgeWebView? = null
            try {
                instrumentation.runOnMainSync {
                    view = FlashForgeWebView(
                        context,
                        BrowserSession(server, "test-token"),
                        onProblem = { results.offer(it.name) },
                        onLogout = { results.offer("logout") },
                        forceLegacyBootstrap = legacy,
                    )
                }
                assertEquals("Bearer test-token", results.poll(15, TimeUnit.SECONDS))
                assertEquals("logout", results.poll(15, TimeUnit.SECONDS))
            } finally {
                instrumentation.runOnMainSync {
                    view?.release()
                }
                runBlocking {
                    withContext(Dispatchers.Main) { clearWebToken(context, server) }
                }
                listener.close()
                host.join(1_000)
            }
        }
    }

    private fun serve(socket: Socket, results: LinkedBlockingQueue<String>) {
        socket.soTimeout = 5_000
        val input = socket.getInputStream().bufferedReader()
        val path = input.readLine()?.split(' ')?.getOrNull(1) ?: return
        var authorization: String? = null
        while (true) {
            val line = input.readLine()?.takeIf { it.isNotEmpty() } ?: break
            if (line.startsWith("Authorization:", ignoreCase = true)) {
                authorization = line.substringAfter(':').trim()
            }
        }

        val body = when (path) {
            "/" -> """
                <!doctype html><script>
                var token = localStorage.getItem('webui-token');
                var options = { headers: { Authorization: 'Bearer ' + token } };
                fetch('/api/printer/status', options).then(function () {
                    options.method = 'POST';
                    return fetch('/api/auth/logout', options);
                });
                </script>
            """.trimIndent()
            "/api/printer/status" -> {
                results.offer(authorization ?: "Bearer header missing")
                "{}"
            }
            "/api/auth/logout" -> {
                results.offer("WebView sent logout directly")
                "{}"
            }
            else -> ""
        }
        val bytes = body.toByteArray()
        val type = if (path == "/") "text/html" else "application/json"
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: $type\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(headers.toByteArray())
            write(bytes)
            flush()
        }
    }
}
