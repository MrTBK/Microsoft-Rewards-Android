package com.msrewards.mobile.data.storage

import android.util.Base64
import com.msrewards.mobile.data.model.AccountsVault
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object VaultBackupHelper {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val random = SecureRandom()
    private const val MAGIC = "TBKVAULT1:"
    private const val ITERATIONS = 65_536

    fun exportEncrypted(vault: AccountsVault, passphrase: String): String {
        require(passphrase.length >= 4) { "Passphrase must be at least 4 characters" }
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val key = deriveKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val plaintext = json.encodeToString(vault).toByteArray(Charsets.UTF_8)
        val ciphertext = cipher.doFinal(plaintext)

        val payload = ByteArray(salt.size + iv.size + ciphertext.size)
        System.arraycopy(salt, 0, payload, 0, salt.size)
        System.arraycopy(iv, 0, payload, salt.size, iv.size)
        System.arraycopy(ciphertext, 0, payload, salt.size + iv.size, ciphertext.size)
        return MAGIC + Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    fun importEncrypted(encoded: String, passphrase: String): AccountsVault {
        require(encoded.startsWith(MAGIC)) { "Invalid backup file format" }
        val raw = Base64.decode(encoded.removePrefix(MAGIC).trim(), Base64.NO_WRAP)
        require(raw.size > 28) { "Corrupted backup file" }
        val salt = raw.copyOfRange(0, 16)
        val iv = raw.copyOfRange(16, 28)
        val ciphertext = raw.copyOfRange(28, raw.size)
        val key = deriveKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        val plaintext = String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        return json.decodeFromString<AccountsVault>(plaintext)
    }

    private fun deriveKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, ITERATIONS, 256)
        val bytes = factory.generateSecret(spec).encoded
        return SecretKeySpec(bytes, "AES")
    }
}
