package com.msrewards.mobile.data.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.msrewards.mobile.data.model.AccountProfile
import com.msrewards.mobile.data.model.AccountSummary
import com.msrewards.mobile.data.model.AccountsVault
import com.msrewards.mobile.data.model.SessionData
import com.msrewards.mobile.data.model.TaskConfig
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecureSessionStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun loadVault(): AccountsVault {
        val encodedVault = prefs.getString(KEY_VAULT_ENC, null)
        if (encodedVault != null) {
            return runCatching {
                val plaintext = decrypt(encodedVault)
                val vault = json.decodeFromString<AccountsVault>(plaintext)
                val validActive = vault.activeAccountId?.takeIf { id -> vault.accounts.any { it.id == id } }
                    ?: vault.accounts.firstOrNull()?.id
                vault.copy(activeAccountId = validActive)
            }.getOrElse { AccountsVault() }
        }

        // Seamless one-time migration from v1 single-account storage
        val legacySession = loadLegacySession()
        if (legacySession.hasWebSession) {
            val legacySummary = loadLegacySummary()
            val legacyConfig = loadLegacyConfig()
            val migrated = AccountProfile(
                label = "Account 1",
                email = legacySession.email.ifBlank { legacySummary.email },
                session = legacySession,
                summary = legacySummary,
                config = legacyConfig
            )
            val vault = AccountsVault(accounts = listOf(migrated), activeAccountId = migrated.id)
            saveVault(vault)
            return vault
        }

        return AccountsVault()
    }

    fun saveVault(vault: AccountsVault) {
        val raw = json.encodeToString(vault)
        val encrypted = encrypt(raw)
        prefs.edit().putString(KEY_VAULT_ENC, encrypted).apply()
    }

    fun clearAll() {
        prefs.edit()
            .remove(KEY_VAULT_ENC)
            .remove(KEY_SESSION_ENC)
            .remove(KEY_SUMMARY)
            .remove(KEY_CONFIG)
            .apply()
    }

    private fun loadLegacySession(): SessionData {
        val encoded = prefs.getString(KEY_SESSION_ENC, null) ?: return SessionData()
        return runCatching {
            json.decodeFromString<SessionData>(decrypt(encoded))
        }.getOrElse { SessionData() }
    }

    private fun loadLegacyConfig(): TaskConfig {
        val raw = prefs.getString(KEY_CONFIG, null) ?: return TaskConfig()
        return runCatching { json.decodeFromString<TaskConfig>(raw) }.getOrElse { TaskConfig() }
    }

    private fun loadLegacySummary(): AccountSummary {
        val raw = prefs.getString(KEY_SUMMARY, null) ?: return AccountSummary()
        return runCatching { json.decodeFromString<AccountSummary>(raw) }.getOrElse { AccountSummary() }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + ciphertext.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(ciphertext, 0, combined, 1 + iv.size, ciphertext.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        val ivSize = combined[0].toInt()
        val iv = combined.copyOfRange(1, 1 + ivSize)
        val ciphertext = combined.copyOfRange(1 + ivSize, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    companion object {
        private const val PREFS_NAME = "msrewards_prefs"
        private const val KEY_VAULT_ENC = "accounts_vault_encrypted_v2"
        private const val KEY_SESSION_ENC = "session_encrypted_v1"
        private const val KEY_CONFIG = "task_config_v1"
        private const val KEY_SUMMARY = "account_summary_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "msrewards_session_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
