package dev.flutterlauncher.home

import android.app.Activity
import android.app.ActivityManager
import android.content.*
import android.database.Cursor
import android.net.Uri
import android.os.*
import org.json.JSONObject
import java.util.UUID

/** The manager owns membership, independent of which task currently supplies the foreground window. */
class PreviewLayers : ContentProvider() {
    private val layers = mutableMapOf<Pair<String, String>, Bundle>()
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate() = true
    @Synchronized override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val b = requireNotNull(extras)
        val id = b.getString(GROUP)!!
        val role = b.getString(ROLE)!!
        val key = id to role
        val other = id to if (role == OutputTargets.HOME) OutputTargets.PAPER else OutputTargets.HOME
        val old = layers[key]
        when (method) {
            "ready" -> {
                val peer = b.getBinder("renderer")!!
                if (old?.getBinder("renderer") == peer) return Bundle()
                try {
                    peer.linkToDeath({ main.post { call("end", null, b) } }, 0)
                } catch (_: RemoteException) { return Bundle() }
                b.putBoolean(SHOW, true)
                layers[key] = b
                update(id)
                if (role == OutputTargets.PAPER) layers[other]?.takeIf { it.getBoolean(SHOW) }?.let { foreground(it) }
            }
            "end" -> if (old != null && old.getString("session") == b.getString("session") &&
                (b.getBinder("renderer") == null || b.getBinder("renderer") == old.getBinder("renderer"))) {
                layers.remove(key)
                layers[other]?.let {
                    it.putBoolean(SHOW, true)
                    update(id)
                    if (b.getBoolean("focus")) foreground(it)
                }
            }
            "toggle" -> if (old != null && old.getString("session") == b.getString("session")) {
                if (b.getBoolean(SHOW) || layers[other]?.getBoolean(SHOW) == true) {
                    old.putBoolean(SHOW, b.getBoolean(SHOW))
                    update(id)
                }
            }
            "tab" -> layers.filterKeys { it.first == id }.values.forEach { it.putString("tab", role) }
            "get" -> Unit
            "all" -> return Bundle().apply { layers.values.forEach { putBundle(it.getString("session"), it) } }
            else -> error("Invalid layer command")
        }
        return Bundle().apply {
            for ((k, v) in layers) if (k.first == id) putBundle(k.second, v)
        }
    }
    private fun foreground(info: Bundle) {
        val task = info.getInt("task")
        requireNotNull(context).getSystemService(ActivityManager::class.java).appTasks
            .firstOrNull { it.taskInfo?.id == task }?.moveToFront()
    }
    private fun update(group: String) {
        val home = layers[group to OutputTargets.HOME]
        val paper = layers[group to OutputTargets.PAPER]
        for (info in listOfNotNull(home, paper)) {
            val endpoint = Messenger(info.getBinder("renderer"))
            runCatching {
                endpoint.send(Message.obtain(null, 1).apply {
                    data = Bundle().apply {
                        putBoolean("desktop", home?.getBoolean(SHOW) == true)
                        putBoolean("paper", paper?.getBoolean(SHOW) == true)
                        putBoolean("hosted", home != null)
                        putBinder("peer", paper?.getBinder("renderer"))
                    }
                })
            }
        }
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun getType(u: Uri): String? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, args: Array<out String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, args: Array<out String>?) = 0

    internal companion object {
        const val GROUP = "previewId"
        const val ROLE = "outputTarget"
        const val SHOW = "layerVisible"
        val uri = Uri.parse("content://dev.flutterlauncher.home.layers")
        fun targets(c: Context, project: String, build: String?): JSONObject {
            if (build != null) return OutputTargets.build(ProjectCompiler(c).build(project, build).receipt.parent)
            val item = ShellProjects(c).get(project)
            return item.catalog?.let(OutputTargets::read) ?: WorkspaceManifest.read(item.directory().toPath()).targets
        }
        fun options(c: Context, project: String, build: String?, role: String?, group: String?): Bundle {
            val targets = targets(c, project, build)
            val target = role ?: if (targets.has(OutputTargets.HOME)) OutputTargets.HOME else OutputTargets.PAPER
            if (!targets.has(target)) throw HostError("invalid_argument", "项目没有 $target 入口")
            return Bundle().apply {
                putString(GROUP, group ?: UUID.randomUUID().toString())
                putString(ROLE, target)
                putString("dartEntry", targets.getString(target))
            }
        }
        fun args(root: Activity) = Bundle().apply {
            for (key in listOf(GROUP, ROLE, "dartEntry")) putString(key, requireNotNull(root.intent.getStringExtra(key)))
        }
        fun info(root: Activity, session: String) = args(root).apply {
            putString("session",session)
            putString("project",root.intent.getStringExtra("project"))
            putString("slot", root.intent.getStringExtra("previewSlot"))
            putString("draft", root.intent.getStringExtra("draft"))
            putInt("task",root.taskId)
        }
        fun command(c: Context, method: String, data: Bundle): Bundle =
            requireNotNull(c.contentResolver.call(uri, method, null, data))
        fun tools(c: Context, project: String, call: ProjectOperation): Map<String, Any?> {
            val rows = list(c).filter { it.getString("project") == project }
            if (call.method == "preview.display") {
                val row = rows.singleOrNull { it.getString("session") == call.argument<String>("session") }
                    ?: throw HostError("preview_unavailable", "预览实例已结束")
                val visible = call.argument<Boolean>("visible") ?: throw HostError("invalid_argument", "Missing visible")
                val updated = command(c,"toggle", Bundle(row).apply { putBoolean(SHOW,visible) })
                val current = updated.getBundle(row.getString(ROLE)) ?: throw HostError("preview_unavailable", "预览实例已结束")
                if (current.getBoolean(SHOW) != visible) throw HostError("invalid_argument", "至少显示一个目标")
                return mapOf("session" to current.getString("session"),"visible" to visible)
            }
            return mapOf("instances" to rows.map {
                mapOf("session" to it.getString("session"), "previewId" to it.getString(GROUP),
                    "target" to it.getString(ROLE), "visible" to it.getBoolean(SHOW),
                    "mode" to it.getString("slot")!!.trimEnd('2'))
            })
        }
        fun list(c: Context): List<Bundle> {
            val b = command(c, "all", Bundle().apply { putString(GROUP, ""); putString(ROLE, "") })
            return b.keySet().mapNotNull { b.getBundle(it) }
        }
    }
}
