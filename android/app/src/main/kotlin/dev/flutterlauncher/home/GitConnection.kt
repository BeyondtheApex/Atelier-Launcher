package dev.flutterlauncher.home

import android.content.Context
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.security.KeyStore
import java.util.Base64

internal object GitNative {
    init { System.loadLibrary("launcher_git") }
    private external fun execute(request: ByteArray): ByteArray

    @Synchronized fun call(op: String, path: java.nio.file.Path, vararg args: String): String {
        require(args.none { '\u0000' in it })
        val bytes = execute(listOf(op, path.toString(), *args).joinToString("\u0000").toByteArray())
        val value = String(bytes, 1, bytes.size - 1, Charsets.UTF_8)
        if (bytes.first() != '+'.code.toByte()) throw IOException(value)
        return value
    }
}

internal data class GitEndpoint(val url: String, val host: String, val ssh: Boolean) {
    // Only github.com itself may receive an account token. No redirects or custom HTTPS ports.
    val githubPath: String? get() {
        val uri = URI(url)
        if (!uri.host.equals("github.com", true) || uri.port !in listOf(-1, if (ssh) 22 else 443)) return null
        return uri.rawPath.removePrefix("/").removeSuffix("/").removeSuffix(".git").takeIf {
            it.matches(Regex("[A-Za-z0-9-]+/[A-Za-z0-9_.-]+")) && it.substringAfter('/') !in setOf(".", "..")
        }
    }

    companion object {
        fun parse(input: String): GitEndpoint {
            val address = input.trim()
            val scp = Regex("""([\w.-]+@[\w.-]+):(.+)""").matchEntire(address)
            val url = if (scp == null) address else "ssh://" + scp.groupValues[1] + "/" + scp.groupValues[2]
            val uri = runCatching { URI(url) }.getOrNull() ?: throw IOException("url")
            val ssh = uri.scheme == "ssh"
            if ((!ssh && uri.scheme != "https") || uri.host == null || uri.rawPath.orEmpty().length < 2 ||
                uri.rawQuery != null || uri.fragment != null || uri.port !in -1..65535 ||
                (uri.rawUserInfo != null && (!ssh || !uri.rawUserInfo.matches(Regex("[a-zA-Z0-9_.-]+")))))
                throw IOException("url")
            val host = uri.host.lowercase() + ":" + (if (uri.port < 0) 22 else uri.port)
            val normalized = if (ssh && uri.rawUserInfo == null) url.replaceFirst("ssh://", "ssh://git@") else url
            return GitEndpoint(normalized, host, ssh)
        }
    }
}

internal class GitConnection(private val app: Context) {
    private val prefs = app.getSharedPreferences("git-hosts", Context.MODE_PRIVATE)
    fun trust(host: String, fingerprint: String) {
        require(fingerprint.matches(Regex("[0-9a-f]{64}")))
        check(prefs.getString(host, fingerprint) == fingerprint)
        prefs.edit().putString(host, fingerprint).apply()
    }

    fun run(op: String, path: java.nio.file.Path, url: String, branch: String, auth: GitAuth) {
        val endpoint = GitEndpoint.parse(url)
        val vault = RemoteVault(app)
        if (endpoint.ssh) {
            GitNative.call(op, path, endpoint.url, branch, "git", vault.privateKey(auth.keyId), prefs.getString(endpoint.host, "").orEmpty(), "")
            return
        }
        val bundle = Files.createTempFile(app.cacheDir.toPath(), "git-ca", ".pem")
        try {
            val roots = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
            Files.newBufferedWriter(bundle).use { out ->
                for (alias in roots.aliases()) if (alias.startsWith("system:")) {
                    val cert = roots.getCertificate(alias) ?: continue
                    out.write("-----BEGIN CERTIFICATE-----\n")
                    out.write(Base64.getEncoder().encodeToString(cert.encoded).chunked(64).joinToString("\n"))
                    out.write("\n-----END CERTIFICATE-----\n")
                }
            }
            val account = auth.accountId.takeIf { it.isNotBlank() }
            val login = if (account == null) auth.user.ifBlank { "git" } else "x-access-token"
            val secret = if (account == null) auth.token else {
                if (endpoint.githubPath == null) throw IOException("url")
                vault.githubToken(account)
            }
            GitNative.call(op, path, endpoint.url, branch, login, secret, "", bundle.toString())
        } finally { Files.deleteIfExists(bundle) }
    }
}
