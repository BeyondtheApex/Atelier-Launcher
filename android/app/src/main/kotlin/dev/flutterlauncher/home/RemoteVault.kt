package dev.flutterlauncher.home

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class GitAuth(val keyId: String, val accountId: String, val user: String, val token: String)
internal data class RemoteIdentity(val id: String, val label: String, val publicKey: String) {
    val ssh get() = publicKey.isNotEmpty()
    val fingerprint get() = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(publicKey.split(' ')[1])))
}

// Catalog entries contain public metadata only. Each secret has a separate Keystore wrapping key.
internal class RemoteVault(context: Context) {
    private val root = context.noBackupFilesDir.resolve("remote-identities")
    private val store get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun alias(id: String) = "launcher.remote.$id"
    private fun record(id: String): AtomicFile {
        require(id.matches(Regex("(ssh-[a-f0-9-]{36}|github-[0-9]+)")))
        return AtomicFile(File(root, id))
    }

    fun list(): List<RemoteIdentity> = synchronized(lock) {
        root.listFiles().orEmpty().filter { it.isFile && '.' !in it.name }.map { file ->
            val doc = JSONObject(record(file.name).readFully().decodeToString())
            RemoteIdentity(file.name, doc.getString("label"), doc.optString("public"))
        }.sortedBy { it.label.lowercase() }
    }

    private fun save(identity: RemoteIdentity, secret: ByteArray) = synchronized(lock) {
        val id = identity.id
        val name = alias(id)
        val key = store.getKey(name, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
        val aes = Cipher.getInstance("AES/GCM/NoPadding")
        aes.init(Cipher.ENCRYPT_MODE, key)
        aes.updateAAD(id.toByteArray())
        val data = Base64.getEncoder().encodeToString(aes.iv + aes.doFinal(secret))
        val doc = JSONObject().put("label", identity.label).put("public", identity.publicKey).put("data", data)
        val file = record(id)
        val out = file.startWrite()
        try {
            out.write(doc.toString().toByteArray())
            file.finishWrite(out)
        } catch (e: Exception) { file.failWrite(out); throw e }
    }

    private fun read(id: String): ByteArray = synchronized(lock) {
        val file = record(id)
        if (!file.baseFile.exists()) throw IOException("auth")
        val doc = JSONObject(file.readFully().decodeToString())
        val data = Base64.getDecoder().decode(doc.getString("data"))
        val aes = Cipher.getInstance("AES/GCM/NoPadding")
        val key = store.getKey(alias(id), null) ?: throw IOException("auth")
        aes.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
        aes.updateAAD(id.toByteArray())
        aes.doFinal(data, 12, data.size - 12)
    }

    fun delete(id: String) = synchronized(lock) {
        val file = record(id)
        store.deleteEntry(alias(id))
        file.delete()
    }

    fun generate(label: String) {
        require(label.isNotBlank() && label.length <= 64)
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val point = (pair.public as ECPublicKey).w
        fun coordinate(n: java.math.BigInteger) = n.toString(16).padStart(64, '0').hexToByteArray()
        val raw = ByteArrayOutputStream()
        val algorithm = "ecdsa-sha2-nistp256"
        DataOutputStream(raw).use { output ->
            for (part in listOf(algorithm.toByteArray(), "nistp256".toByteArray(),
                byteArrayOf(4) + coordinate(point.affineX) + coordinate(point.affineY))) {
                output.writeInt(part.size)
                output.write(part)
            }
        }
        val pub = algorithm + " " + Base64.getEncoder().encodeToString(raw.toByteArray()) + " Launcher"
        val bytes = pair.private.encoded
        try { save(RemoteIdentity("ssh-" + UUID.randomUUID(), label, pub), bytes) }
        finally { bytes.fill(0) }
    }

    fun privateKey(id: String): String {
        if (!id.startsWith("ssh-")) throw IOException("auth")
        val der = read(id)
        return try {
            "-----BEGIN PRIVATE KEY-----\n" + Base64.getEncoder().encodeToString(der).chunked(64).joinToString("\n") +
                "\n-----END PRIVATE KEY-----\n"
        } finally { der.fill(0) }
    }

    fun authorize(userId: Long, login: String, token: String) {
        require(login.isNotBlank() && userId > 0 && token.isNotBlank())
        save(RemoteIdentity("github-$userId", login, ""), token.toByteArray())
    }

    fun githubToken(id: String): String {
        if (!id.startsWith("github-")) throw IOException("auth")
        return read(id).decodeToString()
    }

    companion object { private val lock = Any() }
}
