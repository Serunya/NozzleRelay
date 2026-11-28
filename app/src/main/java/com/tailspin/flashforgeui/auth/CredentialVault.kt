package com.tailspin.flashforgeui.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

@Suppress("UseKtx") // The result of commit() is required to detect a failed write.
internal class CredentialVault(context: Context, storageName: String = "flashforge_connection") {
    private val prefs = context.getSharedPreferences(storageName, Context.MODE_PRIVATE)
    private val keyAlias = "$storageName.credentials"

    fun server(): ServerAddress =
        prefs.getString(SERVER, null)?.let(ServerAddress::parse) ?: ServerAddress.Default

    fun load(server: ServerAddress): Credentials? {
        val encoded = prefs.getString(CREDENTIALS, null) ?: return null
        val encrypted = Base64.decode(encoded, Base64.NO_WRAP)
        require(encrypted.size >= IV_BYTES + TAG_BITS / 8)
        val key = checkNotNull(keyStore().getKey(keyAlias, null) as? SecretKey)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, encrypted, 0, IV_BYTES))
        cipher.updateAAD(server.origin.toByteArray())
        val clear = cipher.doFinal(encrypted, IV_BYTES, encrypted.size - IV_BYTES)
        return try {
            val json = JSONObject(clear.decodeToString())
            val token = json.opt("token") as? String
            Credentials(json.getString("password"), token?.takeIf(::isUsableToken))
        } finally {
            clear.fill(0)
        }
    }

    fun save(server: ServerAddress, credentials: Credentials?) {
        val editor = prefs.edit().putString(SERVER, server.page.toString())
        val password = credentials?.password
        if (password == null) {
            editor.remove(CREDENTIALS)
        } else {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
            cipher.updateAAD(server.origin.toByteArray())
            check(cipher.iv.size == IV_BYTES)
            val clear = JSONObject().put("password", password)
                .put("token", credentials.token)
                .toString()
                .encodeToByteArray()
            try {
                val blob = cipher.iv + cipher.doFinal(clear)
                editor.putString(CREDENTIALS, Base64.encodeToString(blob, Base64.NO_WRAP))
            } finally {
                clear.fill(0)
            }
        }
        check(editor.commit())
    }

    fun forget() {
        // If a write fails, deleting the key still makes any surviving ciphertext unreadable.
        val removed = runCatching { prefs.edit().remove(CREDENTIALS).commit() }.getOrDefault(false)
        val keyRemoved = runCatching { keyStore().deleteEntry(keyAlias) }.isSuccess
        check(removed || keyRemoved)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun encryptionKey(): SecretKey {
        (keyStore().getKey(keyAlias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            generateKey()
        }
    }

    private companion object {
        const val SERVER = "server"
        const val CREDENTIALS = "credentials"
        const val KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
