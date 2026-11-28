package com.tailspin.flashforgeui.auth

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AuthorizationInstrumentedTest {
    private val server = ServerAddress.Default

    @Test
    fun vaultPersistsEncryptedCredentialsAndBindsThemToOrigin() = withVault { context, storageName, vault ->
        val credentials = Credentials("test-password", "test-token")
        vault.save(server, credentials)

        val newVault = CredentialVault(context, storageName)
        assertEquals(server, newVault.server())
        val restored = checkNotNull(newVault.load(server))
        assertEquals(credentials.password, restored.password)
        assertEquals(credentials.token, restored.token)
        val raw = context.getSharedPreferences(storageName, Context.MODE_PRIVATE).all.values
        assertFalse(raw.any { "test-password" in it.toString() || "test-token" in it.toString() })

        val otherOrigin = checkNotNull(ServerAddress.parse("http://10.8.1.0:3001"))
        assertThrows(Exception::class.java) { newVault.load(otherOrigin) }

        newVault.forget()
        assertNull(CredentialVault(context, storageName).load(server))
    }

    @Test
    fun vaultKeepsOnlyTheAddressWhenConsentIsOff() = withVault { context, storageName, vault ->
        vault.save(server, Credentials("test-password", "test-token"))
        val newServer = checkNotNull(ServerAddress.parse("https://printer.example"))
        vault.save(newServer, Credentials(null, "new-token"))

        val newVault = CredentialVault(context, storageName)
        assertEquals(newServer, newVault.server())
        assertNull(newVault.load(newServer))
    }

    private fun withVault(test: (Context, String, CredentialVault) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val storageName = "flashforge_auth_test_${UUID.randomUUID()}"
        val vault = CredentialVault(context, storageName)
        try {
            test(context, storageName, vault)
        } finally {
            vault.forget()
            context.deleteSharedPreferences(storageName)
        }
    }

}
