package dev.atelier.launcher

import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import java.io.File

class PaperLibraryActivity : ComponentActivity() {
    private val owner get() = intent.getStringExtra("profile")
    private val assets by lazy { WallpaperAssets(this) }
    private var photos by mutableStateOf(emptyList<File>())
    private var live by mutableStateOf(emptyList<Pair<String,String>>())
    private var note by mutableStateOf("")
    private var removal by mutableStateOf<File?>(null)
    private var versions by mutableStateOf(emptyList<Pair<String,String>>())
    private val add = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) work {
            val id = withContext(Dispatchers.IO) { assets.importPhoto(uri) }
            refresh()
            if (owner != null) choose(WallpaperLayout.photo(id))
        }
    }
    private fun work(action: suspend () -> Unit) {
        lifecycleScope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { note = e.localizedMessage.orEmpty() }
        }
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val shell = WorkspaceWindow(this) { Screen() }
        shell.title(if (owner == null) "壁纸管理" else "选择壁纸")
        shell.action(R.drawable.studio_plus, R.string.ui_local_image, true) { add.launch(arrayOf("image/*")) }
        ManagerWindow.installShell(this,shell)
    }
    override fun onResume() { super.onResume(); work { refresh() } }

    private suspend fun refresh() = withContext(Dispatchers.IO) {
        photos = File(filesDir,"wallpapers").listFiles().orEmpty().filter { assets.resolve(it.name) != null }.sortedByDescending { it.lastModified() }
        val c = applicationContext
        live = buildList {
            if (PaperPolicy.standalone(c, ProfileStore.BUILTIN)) add(ProfileStore.BUILTIN to getString(R.string.folio_wallpaper))
            for (p in ShellProjects(c).list()) {
                if (PaperPolicy.standalone(c,p.id()) && PreviewLayers.targets(c,p.id(),null).has(OutputTargets.PAPER))
                    add(p.id() to (p.themeName ?: p.name()))
            }
        }.sortedByDescending { it.first == intent.getStringExtra("paper") }
    }

    private fun choose(layout: WallpaperLayout) {
        val id = owner ?: return
        work {
            withContext(Dispatchers.IO) {
                ProfileStore(applicationContext).use { store ->
                    CommonProfiles.checkOwner(store.readableDatabase, id)
                    val wallpaper = ProfileWallpaper(applicationContext,store,id)
                    wallpaper.save(wallpaper.read(),layout)
                }
            }
            finish()
        }
    }

    private fun chooseLive(project: String) {
        if (owner == null) {
            if (project != ProfileStore.BUILTIN) startActivity(Intent(this, ManagerActivity::class.java).putExtra("project",project))
            else WallpaperDeployment.open(this,true)
            return
        }
        if (project == ProfileStore.BUILTIN) {
            PaperPolicy.select(this,owner,project,"")
            note = "已选择内置动态壁纸"
        } else work {
            versions = withContext(Dispatchers.IO) {
                ProjectCompiler(applicationContext).compatibleBuilds(ShellProjects(applicationContext).get(project)).use { list ->
                    list.iterator().asSequence().filter { OutputTargets.build(it.receipt.parent).has(OutputTargets.PAPER) &&
                        OfflinePub.json(it.receipt.parent.resolve(BuildManifest.NAME)).optBoolean("standaloneWallpaper",true)
                    }.map { project to it.id() }.toList()
                }
            }
            if (versions.isEmpty()) startActivity(Intent(this@PaperLibraryActivity, ManagerActivity::class.java)
                .putExtra("project",project).putExtra("builds",true))
        }
    }

    @Composable private fun Screen() {
        LazyColumn(Modifier.fillMaxSize(),contentPadding = PaddingValues(14.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                if (note.isNotEmpty()) Text(note)
                if (owner != null) {
                    WorkspaceRow(R.drawable.studio_brush,"跟随系统壁纸","使用系统当前背景", {
                        choose(WallpaperLayout.read(emptyMap<String,String>()))
                    })
                    WorkspaceRow(R.drawable.studio_sliders,"渐变和图片裁剪","调整当前 Profile 的背景", {
                        startActivity(WallpaperActivity.intent(this@PaperLibraryActivity,CommonProfiles.OWNER,requireNotNull(owner),"settings"))
                    })
                }
                Text("动态壁纸",style = MaterialTheme.typography.titleMedium)
            }
            items(live) { (id,name) ->
                WorkspaceRow(R.drawable.studio_phone,name, if (id == ProfileStore.BUILTIN) "内置" else "项目 · AOT", { chooseLive(id) })
            }
            item {
                Text("图片",style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { add.launch(arrayOf("image/*")) }) { Text("＋ 导入图片") }
            }
            items(photos,key = {it.name}) { photo ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val bitmap by produceState<android.graphics.Bitmap?>(null,photo) {
                        value = withContext(Dispatchers.IO) {
                            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeFile(photo.path,options)
                            options.inJustDecodeBounds = false
                            options.inSampleSize = 1
                            while (maxOf(options.outWidth,options.outHeight) / options.inSampleSize > 512) options.inSampleSize *= 2
                            BitmapFactory.decodeFile(photo.path,options)
                        }
                    }
                    bitmap?.let { Image(it.asImageBitmap(),null,Modifier.size(72.dp,94.dp),contentScale = ContentScale.Crop) }
                    Text(photo.name.take(10),Modifier.weight(1f).padding(12.dp))
                    if (owner != null) TextButton(onClick = { choose(WallpaperLayout.photo(photo.name)) }) { Text("使用") }
                    else TextButton(onClick = { removal = photo }) { Text("删除") }
                }
            }
        }
        if (versions.isNotEmpty()) WorkspaceDialog(onDismissRequest = { versions = emptyList() },title = { Text("选择 AOT 壁纸版本") },
            text = { LazyColumn { items(versions) { (p,b) ->
                TextButton(onClick = {
                    versions = emptyList()
                    WallpaperDeployment.review(this@PaperLibraryActivity,p,b,owner) { note = "已选择动态壁纸" }
                }) { Text(b) }
            } } },confirmButton = {})
        removal?.let { file ->
            WorkspaceDialog(onDismissRequest = { removal = null },title = { Text("删除图片？") },text = { Text("正在使用的图片会保留。") },
                confirmButton = { TextButton(onClick = {
                    removal = null
                    work {
                        withContext(Dispatchers.IO) {
                            ProfileStore(applicationContext).use { store ->
                                CommonProfiles.transaction(store.writableDatabase) {
                                    check(!store.readableDatabase.rawQuery("SELECT 1 FROM scope_values WHERE name='wallpaperAsset' AND value=? LIMIT 1",arrayOf(file.name)).use { it.moveToFirst() }) { "仍有配置引用这张图片" }
                                    check(file.delete())
                                }
                            }
                        }
                        refresh()
                    }
                }) { Text("删除") } },dismissButton = { TextButton(onClick = { removal = null }) { Text("取消") } })
        }
    }
}
