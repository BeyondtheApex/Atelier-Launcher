package dev.atelier.launcher

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*

class ProfilesActivity : ComponentActivity() {
    private val project get() = intent.getStringExtra("project")
    private val selected get() = intent.getStringExtra("profile")
    private lateinit var shell: WorkspaceWindow
    private var rows by mutableStateOf(emptyList<CommonProfiles.Item>())
    private var bound by mutableStateOf<String?>(null)
    private var label by mutableStateOf("")
    private var note by mutableStateOf("")
    private var dialog by mutableStateOf("")
    private var choice by mutableStateOf<Pair<String, List<Pair<String, () -> Unit>>>?>(null)
    private var fonts by mutableStateOf(emptyMap<String, String>())
    private var available by mutableStateOf(emptyMap<String, String>())
    private var icons by mutableStateOf(emptyMap<String, String>())
    private var rules by mutableStateOf(emptyMap<String, String>())
    private var defaultIcon by mutableStateOf("system")
    private var theme by mutableStateOf(ProfileTheme())
    private var granted by mutableStateOf(false)
    private var wallpaper by mutableStateOf("")
    private var overrides by mutableStateOf("")
    private var loading: Job? = null

    private val export = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) task {
            CommonProfiles.export(it, requireNotNull(selected), requireNotNull(contentResolver.openOutputStream(uri,"wt")))
        }
    }

    private fun task(done: () -> Unit = { reload() }, action: (ProfileStore) -> Unit) {
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { ProfileStore(applicationContext).use(action) }
                done()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { note = e.localizedMessage.orEmpty() }
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        shell = WorkspaceWindow(this) { Screen() }
        shell.title(getString(R.string.common_profiles))
        if (selected == null) shell.action(R.drawable.studio_plus, R.string.ui_new_profile, true) { dialog = "新建" }
        ManagerWindow.installShell(this, shell)
    }

    override fun onResume() { super.onResume(); reload() }

    @Suppress("UNCHECKED_CAST")
    private fun reload() {
        loading?.cancel()
        loading = lifecycleScope.launch {
            try {
                val c = applicationContext
                withContext(Dispatchers.IO) {
                    ProfileStore(c).use { store ->
                        val db = store.writableDatabase
                        val active = DesktopDeployment.active(db)
                        val target = project ?: active.project()
                        label = CommonProfiles.projectName(c, target)
                        bound = CommonProfiles.ensure(store, target)
                        rows = CommonProfiles.list(db)
                        val id = selected ?: return@use
                        CommonProfiles.checkOwner(db, id)
                        theme = ProfileTheme.read(store,id)
                        granted = SystemPalette.granted(c)
                        val sets = IconSets(store, id)
                        val sources = sets.handle("iconSets.sources", emptyMap<String,Any>(), "系统图标") { IconPacks(c).list() }
                        icons = ((sources as Map<*, *>)["sources"] as List<Map<String,String>>).associate { it.getValue("id") to it.getValue("label") }
                        rules = sets.routes().rules.mapValues { it.value.toString() }
                        defaultIcon = sets.defaultSource()
                        available = FontLibrary(c).list().associate { it["id"].toString() to it["label"].toString() }
                        fonts = store.values().read(id, CommonProfiles.FONTS, null, true).values().mapValues { it.value.toString() }
                        val live = PaperPolicy.saved(store, id)
                        val paper = ProfileWallpaper(c, store, id).read()
                        wallpaper = if (live != null) "动态 · " + CommonProfiles.projectName(c, live.project)
                            else when (paper.mode()) { "photo" -> "图片 · " + paper.asset()?.take(8); "gradient" -> "渐变"; else -> "跟随系统壁纸" }
                        overrides = db.rawQuery("SELECT project FROM profile_bindings WHERE owner=?",arrayOf(id)).use { cursor ->
                            buildList {
                                while (cursor.moveToNext()) {
                                    val p = cursor.getString(0)
                                    if (if (p == active.project()) PaperPolicy.locked(c, active) else if (p == ProfileStore.BUILTIN) !BuildConfig.ALLOW_OTHER_WALLPAPERS else
                                        runCatching { ShellProjects(c).get(p).catalog?.optBoolean("allowOtherWallpapers",true) == false }.getOrDefault(false))
                                        add(CommonProfiles.projectName(c,p))
                                }
                            }.joinToString("、")
                        }
                    }
                }
                shell.subtitle(if (project != null) label else "应用、布局和外观偏好")
                shell.title(rows.find { it.id == selected }?.name ?: getString(R.string.common_profiles))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { note = e.localizedMessage.orEmpty() }
        }
    }

    private fun bind(id: String) {
        val p = project ?: return
        var active = false
        task(done = {
            if (active) shell.desktopSetup.beforeLeaving(onlyPaper = true) { finish() } else finish()
        }) { store ->
            CommonProfiles.bind(store, p, id)
            active = DesktopDeployment.active(store.readableDatabase).project() == p
        }
    }

    private fun open(id: String) {
        startActivity(Intent(this, ProfilesActivity::class.java).putExtra("profile", id))
    }

    private fun resources(type: Class<*>) = startActivity(Intent(this, type))

    private fun choose(title: String, items: Map<String,String>, manage: Class<*>, select: (String) -> Unit) {
        choice = title to (listOf<Pair<String, () -> Unit>>("＋ 添加或管理" to { resources(manage) }) +
            items.map { (key, value) -> value to { select(key) } })
    }

    @Composable private fun Screen() {
        val id = selected
        val item = rows.firstOrNull { it.id == id }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (note.isNotEmpty()) Text(note, color = MaterialTheme.colorScheme.error)
            if (id == null) {
                Text(when {
                    intent.hasExtra("paper") -> "选择要设置动态壁纸的 Profile。"
                    project != null -> "点选 Profile 绑定到当前项目。使用同一 Profile 的项目会共享修改。"
                    else -> "点选 Profile 编辑。可在项目详情中切换绑定。"
                })
                for (row in rows) {
                    WorkspaceRow(R.drawable.studio_sliders, row.name, (if (row.id == bound) "已绑定 · " else "") +
                        "${row.uses} 个项目 · ${row.id.takeLast(6)}", {
                        when {
                            intent.hasExtra("paper") -> startActivity(Intent(this@ProfilesActivity, PaperLibraryActivity::class.java)
                                .putExtra("profile", row.id).putExtra("paper", intent.getStringExtra("paper")))
                            project == null -> open(row.id)
                            else -> bind(row.id)
                        }
                    })
                }
                if (project != null) TextButton(onClick = { resources(ProfilesActivity::class.java) }) { Text("管理所有 Profile") }
            } else if (item != null) {
                Text("已绑定 ${item.uses} 个项目 · ${item.id.takeLast(6)}", style = MaterialTheme.typography.bodySmall)
                WorkspaceSection(R.string.studio_color_mode) {
                    fun update(key: String, value: String) = task { store ->
                        store.values().write(id, CommonProfiles.THEME, null, mapOf(key to value), emptyList())
                        if (CommonProfiles.owner(store.readableDatabase,store.active()) == id) ProfileTheme.apply(applicationContext)
                    }
                    fun selectTheme(key: String, title: String, options: Map<String,String>) {
                        choice = title to options.map { (value,text) -> text to { update(key,value) } }
                    }
                    WorkspaceRow(R.drawable.studio_sliders,"深浅色",ProfileTheme.modes[theme.mode].orEmpty(), {
                        selectTheme("mode","深浅色",ProfileTheme.modes)
                    })
                    val hex = theme.seed?.let { "%06X".format(it and 0xffffff) } ?: "auto"
                    WorkspaceRow(R.drawable.studio_brush,"调色板",ProfileTheme.colors[hex] ?: "#$hex", {
                        selectTheme("seed","调色板",ProfileTheme.colors)
                    })
                    if (theme.seed != null) {
                        WorkspaceRow(R.drawable.studio_grid,"系统配色风格",theme.style, {
                            selectTheme("style","系统配色风格",SystemPalette.styles.associateWith { it })
                        })
                        if (android.os.Build.VERSION.SDK_INT >= 31 && !granted) {
                            TextButton(onClick = {
                                startActivity(Intent(this@ProfilesActivity, AppearanceActivity::class.java)
                                    .putExtra("colors", true))
                            }) { Text(androidx.compose.ui.res.stringResource(R.string.palette_link)) }
                        }
                    }
                }
                WorkspaceSection(R.string.ui_wallpaper) {
                    WorkspaceRow(R.drawable.studio_brush, "选择壁纸", wallpaper, {
                        startActivity(Intent(this@ProfilesActivity, PaperLibraryActivity::class.java).putExtra("profile", id))
                    })
                    if (overrides.isNotEmpty()) Text("运行 $overrides 时会使用项目配套动态壁纸，保留此处选择。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                WorkspaceSection(R.string.icons_sources) {
                    WorkspaceRow(R.drawable.studio_grid, "默认图标", icons[defaultIcon] ?: "系统图标", {
                        choose("默认图标", icons, IconManagerActivity::class.java) { key ->
                            task { it.values().write(id, CommonProfiles.LIBRARY, null, mapOf("iconSource" to key), emptyList()) }
                        }
                    })
                    icons.filterKeys { it != "system" }.forEach { (source, name) ->
                        WorkspaceRow(R.drawable.studio_layers, "$name · 替补", icons[rules[source]] ?: "系统图标", {
                            choose("选择替补图标", icons - source, IconManagerActivity::class.java) { dest ->
                                task { store ->
                                    CommonProfiles.transaction(store.writableDatabase) {
                                        IconSets(store,id).handle("iconSets.setFallback", mapOf("source" to source,
                                            "fallback" to if (dest == "system") "" else dest), "") { emptyList() }
                                    }
                                }
                            }
                        })
                    }
                }
                WorkspaceSection(R.string.workspace_font_library) {
                    for ((key,title) in mapOf("body" to "正文", "title" to "标题", "numbers" to "数字")) {
                        WorkspaceRow(R.drawable.studio_type, title, available[fonts[key] ?: "system"] ?: "系统字体", {
                            choose(title, available, FontManagerActivity::class.java) { font ->
                                task { it.values().write(id, CommonProfiles.FONTS, null, mapOf(key to font), emptyList()) }
                            }
                        })
                    }
                }
                Row {
                    for (op in listOf("重命名","复制","导出","删除")) TextButton(onClick = {
                        if (op == "导出") export.launch("Profile-${id.takeLast(6)}.zip") else dialog = op
                    }, enabled = op != "删除" || item.uses == 0) { Text(op) }
                }
                Text("导出包含应用整理数据与资源引用，不包含字体、图标和壁纸原件。已绑定的 Profile 需先解绑才能删除。", style = MaterialTheme.typography.bodySmall)
            }
        }
        choice?.let { (title, actions) ->
            WorkspaceDialog(onDismissRequest = { choice = null }, title = { Text(title) }, text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    for ((name, action) in actions) TextButton(onClick = { choice = null; action() }) { Text(name) }
                }
            }, confirmButton = { TextButton(onClick = { choice = null }) { Text("关闭") } })
        }
        if (dialog.isNotEmpty()) {
            val op = dialog
            var name by remember(op) { mutableStateOf(when (op) { "复制" -> item?.name + " 副本"; "新建" -> label; else -> item?.name.orEmpty() }) }
            WorkspaceDialog(onDismissRequest = { dialog = "" }, title = { Text("$op Profile") }, text = {
                if (op == "删除") Text("删除「$name」后无法恢复。") else OutlinedTextField(name, { name = it.take(128) }, singleLine = true)
            }, confirmButton = {
                Button(enabled = name.isNotBlank(), onClick = {
                    dialog = ""
                    var created: String? = null
                    task(done = {
                        if (op == "删除") finish()
                        else if (created != null && project != null) bind(requireNotNull(created))
                        else if (created != null) open(requireNotNull(created)) else reload()
                    }) { store ->
                        val db = store.writableDatabase
                        when (op) {
                            "删除" -> check(db.delete("profiles","id=? AND project=? AND NOT EXISTS(SELECT 1 FROM profile_bindings WHERE owner=?)", arrayOf(id,CommonProfiles.OWNER,id)) == 1)
                            "重命名" -> db.execSQL("UPDATE profiles SET name=? WHERE id=? AND project=?",arrayOf(name.trim(),id,CommonProfiles.OWNER))
                            else -> created = CommonProfiles.add(db,name,if (op == "复制") id else null)
                        }
                    }
                }) { Text("确定") }
            }, dismissButton = { TextButton(onClick = { dialog = "" }) { Text("取消") } })
        }
    }
}
