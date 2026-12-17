package dev.flutterlauncher.home

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object ModelVault {
    private const val ALIAS = "launcher.model.credentials.v1"
    private const val PROVIDER = "AndroidKeyStore"

    @Synchronized private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (store.getKey(ALIAS, null) as SecretKey?)?.let { return it }
        if (!create) throw GeneralSecurityException("missing key")
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return generator.generateKey()
    }

    @JvmStatic fun encrypt(context: Context, id: String, endpoint: String, input: String): ByteArray {
        if (input.isEmpty()) return byteArrayOf()
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(true))
            cipher.updateAAD((id + "\n" + endpoint).toByteArray())
            return cipher.iv + cipher.doFinal(input.toByteArray())
        } catch (failure: Exception) {
            throw HostError("credential_error", context.getString(R.string.model_key_save))
        }
    }

    @JvmStatic fun decrypt(context: Context, id: String, endpoint: String, encrypted: ByteArray): String {
        if (encrypted.isEmpty()) return ""
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, encrypted, 0, 12))
            cipher.updateAAD((id + "\n" + endpoint).toByteArray())
            return cipher.doFinal(encrypted, 12, encrypted.size - 12).decodeToString()
        } catch (failure: Exception) {
            throw HostError("credential_error", context.getString(R.string.model_key_read))
        }
    }
}
