package dev.flutterlauncher.home

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class RemoteFailure(val messageId: Int) : IOException()
internal data class RepositoryDetails(val description: String = "", val homepage: String = "") {
    val validHomepage: Boolean get() {
        if (homepage.isBlank()) return true
        val url = homepage.trim().toHttpUrlOrNull() ?: return false
        return url.username.isEmpty() && url.password.isEmpty()
    }

    // Omitting an unchanged field preserves it, while an explicit empty string clears it.
    fun changes(previous: RepositoryDetails): Map<String, String> = buildMap {
        if (description != previous.description) put("description", description.trim())
        if (homepage != previous.homepage) put("homepage", homepage.trim())
    }
}

internal data class GitHubRepository(val path: String, val privateRepo: Boolean, val admin: Boolean,
    val details: RepositoryDetails, val defaultBranch: String) {
    val url get() = "https://github.com/$path.git"
}

internal object GitHub {
    private val http = OkHttpClient.Builder().callTimeout(25, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
    private const val api = "https://api.github.com"
    const val devicePage = "https://github.com/login/device"

    private fun send(request: Request.Builder): JSONObject {
        val call = request.header("User-Agent", "FlutterLauncher-Android").header("Accept", "application/json").build()
        http.newCall(call).execute().use { response ->
            if (!response.isSuccessful) throw RemoteFailure(when (response.code) {
                401 -> R.string.remote_expired
                403, 404 -> R.string.remote_denied
                422 -> R.string.remote_conflict
                else -> R.string.remote_problem
            })
            return JSONObject(requireNotNull(response.body).string())
        }
    }

    private fun request(client: String, path: String, vararg params: Pair<String, String>): JSONObject {
        val form = FormBody.Builder().add("client_id", client)
        params.forEach { (k, v) -> form.add(k, v) }
        return send(Request.Builder().url("https://github.com/login/$path").post(form.build()))
    }

    // Call from an IO coroutine. The device code and unapproved grant never leave memory.
    suspend fun authorize(client: String, vault: RemoteVault, display: (String) -> Unit) {
        val grant = request(client, "device/code", "scope" to "repo")
        if (grant.has("error") || !grant.has("device_code")) throw RemoteFailure(R.string.remote_client_error)
        display(grant.getString("user_code"))
        val start = System.nanoTime()
        val lifetime = grant.getLong("expires_in") * 1000L
        var interval = grant.optLong("interval", 5).coerceAtLeast(5)
        while (true) {
            delay(interval * 1000)
            if ((System.nanoTime() - start) / 1000000 >= lifetime) throw RemoteFailure(R.string.remote_code_expired)
            val reply = request(client, "oauth/access_token", "device_code" to grant.getString("device_code"),
                "grant_type" to "urn:ietf:params:oauth:grant-type:device_code")
            when (reply.optString("error")) {
                "authorization_pending" -> continue
                "slow_down" -> { interval = maxOf(interval + 5, reply.optLong("interval")); continue }
                "expired_token" -> throw RemoteFailure(R.string.remote_code_expired)
                "access_denied" -> throw RemoteFailure(R.string.remote_declined)
                "" -> {
                    val token = reply.getString("access_token")
                    val user = send(Request.Builder().url("$api/user").header("Authorization", "Bearer $token"))
                    currentCoroutineContext().ensureActive()
                    vault.authorize(user.getLong("id"), user.getString("login"), token)
                    return
                }
                else -> throw RemoteFailure(R.string.remote_client_error)
            }
        }
    }

    private fun repo(vault: RemoteVault, account: String, path: String?, payload: JSONObject?): GitHubRepository {
        val endpoint = if (path == null) "$api/user/repos" else {
            require(GitEndpoint.parse("https://github.com/$path.git").githubPath == path)
            "$api/repos/$path"
        }
        val token = vault.githubToken(account)
        val request = Request.Builder().url(endpoint).header("Authorization", "Bearer $token")
            .header("X-GitHub-Api-Version", "2022-11-28")
        if (payload != null) request.method(if (path == null) "POST" else "PATCH",
            payload.toString().toRequestBody("application/json".toMediaType()))
        val data = send(request)
        val actual = data.getString("full_name")
        if (path != null && !actual.equals(path, true)) throw RemoteFailure(R.string.remote_problem)
        fun field(key: String) = if (data.isNull(key)) "" else data.getString(key)
        return GitHubRepository(actual, data.getBoolean("private"), data.optJSONObject("permissions")?.optBoolean("admin") == true,
            RepositoryDetails(field("description"), field("homepage")), field("default_branch"))
    }

    fun create(vault: RemoteVault, account: String, name: String, privateRepo: Boolean, details: RepositoryDetails): GitHubRepository {
        if (!validName(name)) throw RemoteFailure(R.string.remote_conflict)
        if (!details.validHomepage) throw RemoteFailure(R.string.remote_bad_homepage)
        val fields = JSONObject(details.changes(RepositoryDetails()))
        return repo(vault, account, null, fields.put("name", name).put("private", privateRepo).put("auto_init", false))
    }

    fun updateDetails(vault: RemoteVault, account: String, previous: GitHubRepository, details: RepositoryDetails): GitHubRepository {
        val changes = details.changes(previous.details)
        if (changes.isEmpty()) return previous
        if ("homepage" in changes && !details.validHomepage) throw RemoteFailure(R.string.remote_bad_homepage)
        val current = inspect(vault, account, previous.path)
        if (!current.admin) throw RemoteFailure(R.string.remote_denied)
        if (current.details.changes(previous.details).keys.any { it in changes }) throw IOException("stale")
        return repo(vault, account, previous.path, JSONObject(changes))
    }

    fun validName(name: String) = name.matches(Regex("[a-zA-Z0-9_.-]{1,100}")) && name !in setOf(".", "..") &&
        !name.endsWith(".git", ignoreCase = true)

    fun inspect(vault: RemoteVault, account: String, path: String) = repo(vault, account, path, null)

    fun changeVisibility(vault: RemoteVault, account: String, previous: GitHubRepository): GitHubRepository {
        check(previous.admin)
        val current = inspect(vault, account, previous.path)
        if (!current.admin || current.privateRepo != previous.privateRepo) throw IOException("stale")
        return repo(vault, account, previous.path, JSONObject().put("private", !previous.privateRepo))
    }
}
