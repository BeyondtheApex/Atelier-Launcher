package dev.flutterlauncher.home

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import kotlinx.coroutines.*
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.server.forward.RejectAllForwardingFilter
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.UserAuthPasswordFactory
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import android.util.Base64

internal object LauncherLink {
    const val SERVICE = "_launcherlink._tcp."
    private const val TAG = "LauncherLink"
    private const val USER = "launcher-link"
    private const val MAX_REQUEST = 8 * 1024 * 1024
    private val random = SecureRandom()
    private val workers = ThreadPoolExecutor(1, 4, 15, TimeUnit.SECONDS, ArrayBlockingQueue(8)).apply {
        allowCoreThreadTimeOut(true)
    }
    @Volatile private var endpoint: Endpoint? = null

    private fun prefs(context: Context) = context.getSharedPreferences("launcher_link", Context.MODE_PRIVATE)
    private fun bytes(value: String) = Base64.decode(value, Base64.DEFAULT)
    private fun encoded(value: ByteArray) = Base64.encodeToString(value, Base64.NO_WRAP)
    internal fun token() = Base64.encodeToString(ByteArray(32).also(random::nextBytes), Base64.NO_WRAP or Base64.URL_SAFE)

    @Synchronized fun start(context: Context) {
        val app = context.applicationContext
        if (endpoint != null || prefs(app).getString("token", null) == null) return
        if (android.os.Build.VERSION.SDK_INT >= 37 &&
            app.checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        runCatching {
            org.apache.sshd.common.util.io.PathUtils.setUserHomeFolderResolver { app.filesDir.toPath() }
            // Migrate the previous single-project grant before opening the listener.
            ProfileStore(app).use { RuntimeActions.recoverManager(it.writableDatabase) }
            prefs(app).edit().remove("project").apply()
            endpoint = Endpoint(app)
        }.onFailure { Log.w(TAG, "Unable to open Launcher Link", it) }
    }

    @Synchronized fun pair(context: Context): JSONObject {
        val settings = prefs(context)
        val id = settings.getString("id", null) ?: UUID.randomUUID().toString()
        stop()
        check(settings.edit().putString("token", token()).putString("id", id)
            .remove("project").commit())
        start(context)
        return requireNotNull(endpoint) { "Launcher Link could not start" }.pairing()
    }

    @Synchronized fun revoke(context: Context) {
        check(prefs(context).edit().remove("token").remove("project").commit())
        stop()
    }

    @Synchronized fun stop() {
        endpoint?.close()
        endpoint = null
    }

    fun paired(context: Context) = prefs(context).contains("token")

    @Synchronized fun disconnectProject(project: String) { endpoint?.disconnect(project) }

    @Volatile var runnerStatus = "starting"
        private set
    fun listening() = endpoint != null

    fun runnerHint(status: String): Int? = when (status) {
        "ready", "starting" -> null
        "runner_absent" -> R.string.runner_absent
        "identity_mismatch" -> R.string.runner_identity_mismatch
        "runner_bind_rejected" -> R.string.runner_bind_rejected
        else -> R.string.link_setup
    }

    private class Endpoint(private val app: Context) {
        private val settings = prefs(app)
        private val secret = requireNotNull(settings.getString("token", null))
        private val id = requireNotNull(settings.getString("id", null))
        private val name = android.os.Build.MODEL
        private val workspaceEpoch = UUID.randomUUID().toString()
        private val key = loadKey()
        private val fingerprint = KeyUtils.getFingerPrint(key.public)
        private val workspaces = mutableMapOf<String, LinkWorkspace>()
        private val projects = ShellProjects(app)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        @Volatile private var closed = false
        private val nsd = app.getSystemService(NsdManager::class.java)
        private val announcement = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) = Log.w(TAG, "Discovery registration failed: $error").let {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) {}
        }
        private val server = SshServer.setUpDefaultServer().apply {
            keyPairProvider = KeyPairProvider.wrap(key)
            userAuthFactories = listOf(UserAuthPasswordFactory.INSTANCE)
            passwordAuthenticator = org.apache.sshd.server.auth.password.PasswordAuthenticator { username, password, _ ->
                username == USER && MessageDigest.isEqual(secret.toByteArray(), password.toByteArray())
            }
            forwardingFilter = RejectAllForwardingFilter.INSTANCE
            commandFactory = org.apache.sshd.server.command.CommandFactory { _, operation ->
                require(operation == "launcher-link-rpc")
                RpcCommand(::request)
            }
            CoreModuleProperties.AUTH_TIMEOUT.set(this, Duration.ofSeconds(15))
            CoreModuleProperties.IDLE_TIMEOUT.set(this, Duration.ofMinutes(2))
        }.also { ssh ->
            val savedPort = settings.getInt("port", 0).takeIf { it in 1024..65535 } ?: 0
            ssh.port = savedPort
            try {
                ssh.start()
            } catch (occupied: BindException) {
                if (savedPort == 0) throw occupied
                ssh.port = 0
                ssh.start()
            }
        }
        private val port = (server.boundAddresses.first() as InetSocketAddress).port

        init {
            scope.launch {
                var backoff = 1000L
                while (isActive) {
                    try {
                        withRunner(app) { _, _ ->
                            runnerStatus = "ready"
                            backoff = 1000L
                            awaitCancellation()
                        }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (failure: Exception) {
                        runnerStatus = HostError.from(failure).code
                        delay(backoff)
                        backoff = minOf(30000L, backoff * 2)
                    }
                }
            }
            settings.edit().putInt("port", port).apply()
            runCatching {
                nsd.registerService(NsdServiceInfo().apply {
                    serviceName = "LauncherLink-${id.take(8)}"
                    serviceType = SERVICE
                    setPort(this@Endpoint.port)
                    setAttribute("id", id)
                    setAttribute("name", name)
                    setAttribute("fingerprint", fingerprint)
                }, NsdManager.PROTOCOL_DNS_SD, announcement)
            }.onFailure { Log.w(TAG, "Discovery unavailable", it) }
        }

        fun pairing(): JSONObject = JSONObject().put("id", id).put("name", name).put("secret", secret)
            .put("fingerprint", fingerprint).put("port", port)
            .put("addresses", JSONArray(app.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork
                ?.let { app.getSystemService(android.net.ConnectivityManager::class.java).getLinkProperties(it) }
                ?.linkAddresses.orEmpty().mapNotNull { address ->
                    (address.address as? java.net.Inet4Address)?.hostAddress?.takeIf { !address.address.isLoopbackAddress }
                }))

        @Synchronized fun disconnect(project: String) {
            workspaces.remove(project)?.close()
        }

        fun close() {
            closed = true
            scope.cancel()
            runnerStatus = "starting"
            synchronized(this) { workspaces.keys.toList().forEach(::disconnect) }
            runCatching { nsd.unregisterService(announcement) }
            runCatching { server.stop(true) }
        }

        private fun loadKey(): KeyPair {
            val public = settings.getString("public", null)
            val private = settings.getString("private", null)
            if (public != null && private != null) {
                val factory = KeyFactory.getInstance("RSA")
                return KeyPair(factory.generatePublic(X509EncodedKeySpec(bytes(public))),
                    factory.generatePrivate(PKCS8EncodedKeySpec(bytes(private))))
            }
            return KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair().also {
                check(settings.edit().putString("public", encoded(it.public.encoded))
                    .putString("private", encoded(it.private.encoded)).commit())
            }
        }

        private fun denied(): Nothing = throw HostError("project_not_shared", app.getString(R.string.link_denied))

        private fun grant(project: String): String {
            if (closed || project == ProfileStore.BUILTIN) denied()
            return ProfileStore(app).use { StudioSettings.remoteGrant(it.readableDatabase, project) } ?: denied()
        }

        private fun info(project: ShellProjects.Project) = mapOf("id" to project.id(), "name" to project.name(), "entry" to project.entry(),
            "targets" to PreviewLayers.targets(app,project.id(),null))

        @Synchronized private fun workspace(project: String, permission: String): LinkWorkspace {
            if (grant(project) != permission) denied()
            return workspaces.getOrPut(project) { LinkWorkspace(app, project, "link-$id-$project-$permission") }
        }

        private fun request(request: JSONObject): JSONObject {
            check(!closed)
            val action = request.getString("method")
            val args = request.optJSONObject("arguments") ?: JSONObject()
            val project = args.remove("projectId") as? String
            val result: Any? = when (action) {
                "device.status" -> mapOf("device" to id, "name" to name, "protocol" to 2,
                    "workspaceEpoch" to workspaceEpoch, "runner" to runnerStatus,
                    "overlayAllowed" to android.provider.Settings.canDrawOverlays(app),
                    "setup" to runnerHint(runnerStatus)?.let { app.getString(it) })
                "projects.list" -> ProfileStore(app).use { store ->
                    projects.list().filter { StudioSettings.remoteGrant(store.readableDatabase, it.id()) != null }.map(::info)
                }
                "projects.create", "projects.copy" -> {
                    val source = if (action == "projects.copy") args.getString("sourceProjectId") else null
                    val target = ProjectCreations.remote(app, id, args.getString("requestId"), args.getString("name"), source, ::grant)
                    grant(target)
                    info(projects.get(target))
                }
                "tools.list" -> catalog()
                else -> {
                    if (project == null) throw HostError("project_required", "Select a shared project with projects.select or pass projectId")
                    val permission = grant(project)
                    val value = execute(action, project, permission, args)
                    if (closed || ProfileStore(app).use { StudioSettings.remoteGrant(it.readableDatabase, project) } != permission) {
                        if (action == "dart.start" || action == AutomationTools.SCRIPT) RunnerDartClient.cancel("agent:link-$id-$project-$permission")
                        denied()
                    }
                    if (action == "preview.capture" || action == "dart.capture") return image(project, action, value as Map<*, *>)
                    value
                }
            }
            return JSONObject().put("result", JSONObject.wrap(result))
        }

        private val operations by lazy { HostOperations.get(app) }
        private val names by lazy { operations.agentTools.filter { it in LinkPolicy.operations } }

        private fun catalog() = (names + LinkPolicy.git + AutomationTools.names).map { operation ->
            val contract = if (operation in LinkPolicy.git) GitAgentTools.describeLink(operation)
                else if (operation in AutomationTools.names) AutomationTools.describe(operation) else operations.describe(operation)
            val description = when (operation) {
                "preview.start" -> "Start JIT or AOT. Pass target and previewId to attach to a running preview. Poll preview.list for readiness."
                "preview.restart" -> "Restart the selected project preview directly on the phone."
                "preview.stop" -> "Stop the selected project preview directly on the phone."
                else -> contract["description"]
            }
            mapOf("name" to operation, "description" to description, "inputSchema" to contract["parameters"])
        } + listOf(
            sharedTool("packages.shared", "List editable device-wide Dart packages and links in the selected project."),
            sharedTool("packages.link", "Link an existing shared Dart package under packages/<name> and resolve its path dependency. Edits are shared. Use packages.remove to unlink."),
            sharedTool("packages.createShared", "Create and link a new device-wide editable Dart package. Optionally seed it from a local release of the same name and version."),
            mapOf("name" to "dart.catalog", "description" to "List Dart tools registered in this project",
                "inputSchema" to mapOf("type" to "object", "properties" to emptyMap<String, String>())),
            mapOf("name" to "dart.invoke", "description" to "Call a Dart tool registered by this project",
                "inputSchema" to AgentHostTools.describe(app, "dart.invoke")["parameters"])
        )

        private fun sharedTool(name: String, description: String): Map<String, Any> {
            val fields = when (name) {
                "packages.shared" -> emptyList()
                "packages.createShared" -> listOf("name", "version")
                else -> listOf("name")
            }
            return mapOf("name" to name, "description" to description,
                "inputSchema" to mapOf("type" to "object", "additionalProperties" to false,
                    "properties" to fields.associateWith { mapOf("type" to "string") }, "required" to fields.take(1)))
        }

        private fun execute(action: String, project: String, permission: String, args: JSONObject): Any? {
            val workspace by lazy { workspace(project, permission) }
            return when (action) {
                "projects.select" -> info(projects.get(project))
                in AutomationTools.names -> AutomationTools.invoke(app, project, action, args, "agent:" + workspace.owner, false) {
                    !closed && grant(project) == permission
                }
                in LinkPolicy.git -> GitAgentTools.invokeLink(app, project, action, args)
                "packages.shared" -> DraftTransfer(app, project).metadata(action)
                "packages.createShared", "packages.link" -> PackageCalls.link(app, project, args.getString("name"),
                    action == "packages.createShared", args.opt("version") as? String)
                "dart.catalog" -> DartAgentTools.catalog(project)
                "dart.invoke" -> DartAgentTools.invoke(app, project, args.getString("tool"), args.getString("version"),
                    args.getJSONObject("arguments"), UUID.randomUUID().toString()) { Thread.currentThread().isInterrupted }
                "workspace.prepare" -> mapOf("project" to project, "workspaceEpoch" to workspaceEpoch,
                    "lease" to workspace.prepare(args.getString("requestId")))
                "workspace.validate" -> mapOf("valid" to workspace.valid(args.getString("lease")), "workspaceEpoch" to workspaceEpoch)
                "workspace.sftp" -> workspace.connection(args.getString("lease"))
                "workspace.replaceFile" -> workspace.replaceFile(args.getString("lease"), args.getString("from"), args.getString("to"))
                "workspace.close" -> workspace.release(args.getString("lease"))
                in LinkPolicy.previews -> {
                    val values = HostOperations.value(args) as Map<*, *>
                    OperationSchema.arguments(operations.describe(action), values)
                    RuntimeActions.submit(app, project, ProjectOperation(action, values), permission)
                }
                else -> {
                    if (action !in names) throw HostError("undeclared", "Unavailable through Launcher Link")
                    val owner = if (action.startsWith("dart.")) workspace.owner else null
                    AgentHostTools.invoke(app, project, action, args, owner)
                }
            }
        }

        private fun image(project: String, action: String, value: Map<*, *>): JSONObject {
            val capture = value["capture"] as String
            require(capture == java.io.File(capture).name)
            val directory = if (action == "dart.capture") RunnerDartClient.frames(app) else PreviewCapture.directory(app, project)
            val file = directory.resolve(capture)
            if (file.length() !in 1..(8L * 1024 * 1024)) throw HostError("capture_unavailable", "Capture was removed or exceeds the transfer limit")
            return JSONObject().put("result", JSONObject(value.filterKeys { it != "file" }))
                .put("image", encoded(file.readBytes()))
        }
    }

    private class RpcCommand(private val request: (JSONObject) -> JSONObject) : Command {
        private lateinit var input: InputStream
        private lateinit var output: OutputStream
        private lateinit var callback: ExitCallback
        private var task: java.util.concurrent.Future<*>? = null
        override fun setInputStream(stream: InputStream) { input = stream }
        override fun setOutputStream(stream: OutputStream) { output = stream }
        override fun setErrorStream(stream: OutputStream) {}
        override fun setExitCallback(value: ExitCallback) { callback = value }
        override fun start(channel: ChannelSession, env: Environment) {
            val dispatched = runCatching {
                workers.submit {
                    try {
                        val data = java.io.DataInputStream(input)
                        val length = data.readInt()
                        require(length in 1..MAX_REQUEST)
                        val bytes = ByteArray(length).also(data::readFully)
                        val response = try { request(JSONObject(bytes.toString(Charsets.UTF_8))) }
                            catch (failure: Exception) {
                                val error = when (failure) {
                                    is org.json.JSONException, is IllegalArgumentException -> HostError("invalid_argument", "Invalid request")
                                    else -> HostError.from(failure)
                                }
                                JSONObject().put("error", if (error.code == "runner_absent") "runner_not_installed" else error.code)
                                    .put("message", error.message).put("details", JSONObject.wrap(error.details))
                            }
                        output.write(response.toString().toByteArray(Charsets.UTF_8))
                        output.flush()
                        callback.onExit(0)
                    } catch (_: Exception) { callback.onExit(1) }
                }
            }
            task = dispatched.getOrNull()
            if (task == null) callback.onExit(1)
        }
        override fun destroy(channel: ChannelSession) { task?.cancel(true) }
    }
}
