package com.mobilerun.portal.ai

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecureApiKeyStorage(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun save(providerId: String, secrets: AIProviderSecrets) {
        require(providerId.isNotBlank())
        val payload = JSONObject().apply {
            put("apiKey", secrets.apiKey)
            put("headers", JSONObject(secrets.customHeaders))
        }.toString().toByteArray(StandardCharsets.UTF_8)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val encrypted = cipher.doFinal(payload)
            val value = JSONObject().apply {
                put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                put("ciphertext", Base64.encodeToString(encrypted, Base64.NO_WRAP))
            }.toString()
            check(preferences.edit().putString(providerId, value).commit()) {
                "Could not persist encrypted provider credentials"
            }
        } finally {
            payload.fill(0)
        }
    }

    @Synchronized
    fun get(providerId: String): AIProviderSecrets? {
        val stored = preferences.getString(providerId, null) ?: return null
        val encrypted = JSONObject(stored)
        val iv = Base64.decode(encrypted.getString("iv"), Base64.NO_WRAP)
        val ciphertext = Base64.decode(encrypted.getString("ciphertext"), Base64.NO_WRAP)
        val plaintext = Cipher.getInstance(TRANSFORMATION).run {
            init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_LENGTH_BITS, iv))
            doFinal(ciphertext)
        }
        return try {
            val value = JSONObject(String(plaintext, StandardCharsets.UTF_8))
            val headersJson = value.optJSONObject("headers") ?: JSONObject()
            val headers = buildMap {
                val names = headersJson.keys()
                while (names.hasNext()) {
                    val name = names.next()
                    put(name, headersJson.getString(name))
                }
            }
            AIProviderSecrets(value.getString("apiKey"), headers)
        } finally {
            plaintext.fill(0)
        }
    }

    @Synchronized
    fun delete(providerId: String) {
        preferences.edit { remove(providerId) }
    }

    @Synchronized
    fun clearAll() {
        check(preferences.edit().clear().commit()) { "Could not clear encrypted provider credentials" }
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
    }

    @Synchronized
    fun contains(providerId: String): Boolean = preferences.contains(providerId)

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            generateKey()
        }
    }

    companion object {
        private const val PREFERENCES_NAME = "mobilerun_ai_secrets"
        private const val ANDROID_KEY_STORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "mobilerun.ai.providers.credentials.v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_LENGTH_BITS = 128
    }
}
