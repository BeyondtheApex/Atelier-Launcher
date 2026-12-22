package dev.atelier.launcher

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*

internal class WallpaperState(private val app: Application) : AndroidViewModel(app) {
    private lateinit var profile: String
    private lateinit var original: WallpaperLayout
    var draft by mutableStateOf<WallpaperLayout?>(null)
        private set
    var subtitle by mutableStateOf("")
        private set
    var picture by mutableStateOf<Bitmap?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var message by mutableStateOf("")
        private set
    var failureCode by mutableStateOf<String?>(null)
        private set
    var saved by mutableStateOf<Bundle?>(null)
        private set
    var published by mutableStateOf<Bundle?>(null)
        private set
    private var publishing = false
    private var importing: Uri? = null
    private var preview: Job? = null
    val canPublish get() = !busy && draft != null && draft == original && draft?.mode() != "system"

    private suspend fun <T> access(block: (ProfileWallpaper) -> T): T = withContext(Dispatchers.IO) {
        ProfileStore(app).use { block(ProfileWallpaper(app, it, profile)) }
    }

    fun start(project: String, id: String, state: Bundle?) {
        if (::profile.isInitialized) return
        profile = id
        work {
            original = unpack(state?.getBundle("original")) ?: access { it.read() }
            val restored = unpack(state?.getBundle("draft")) ?: original
            update(restored)
            subtitle = withContext(Dispatchers.IO) {
                val name = if (project == CommonProfiles.OWNER) "Profile" else if (project == ProfileStore.BUILTIN) app.getString(R.string.ui_built_in_portrait_desktop)
                    else ShellProjects(app).get(project).name()
                val profileName = ProfileStore(app).use { db -> if (project == CommonProfiles.OWNER) CommonProfiles.list(db.readableDatabase).find { it.id == id }?.name else db.forProject(project).find { it.id() == id }?.displayName(app) }
                listOfNotNull(name, profileName).joinToString(" / ")
            }
            choosing = state?.getBoolean("choosing") == true
            published = state?.getBundle("published")
            saved = state?.getBundle("saved")
            if (state?.getBoolean("publishing") == true && published == null) {
                throw HostError("outcome_unknown", app.getString(R.string.ui_publishing_was_interrupted_check_the_wallpaper_in))
            }
            state?.getString("importing")?.let { loadPhoto(Uri.parse(it)) }
        }
    }

    fun snapshot(out: Bundle) {
        if (::original.isInitialized) out.putBundle("original", pack(original))
        draft?.let { out.putBundle("draft", pack(it)) }
        out.putString("importing", importing?.toString())
        out.putBoolean("choosing", choosing)
        out.putBoolean("publishing", publishing)
        out.putBundle("published", published)
        out.putBundle("saved", saved)
    }
    private fun pack(layout: WallpaperLayout) = Bundle().apply { layout.settings().forEach(::putString) }
    private fun unpack(data: Bundle?) = data?.let { WallpaperLayout.read(it.keySet().associateWith(it::getString)) }

    fun update(layout: WallpaperLayout) {
        preview?.cancel()
        draft = layout
        picture = null
        if (layout.mode() == "system") return
        preview = viewModelScope.launch {
            delay(65)
            try {
                picture = access { it.renderer.render(layout, it.renderer.display(640)) }
            }
            catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { message = error.localizedMessage.orEmpty() }
        }
    }

    private fun work(task: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = ""
        failureCode = null
        viewModelScope.launch {
            try { task() }
            catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                failureCode = (error as? HostError)?.code ?: "publish_failed"
                message = error.localizedMessage.orEmpty()
            } finally { busy = false; publishing = false; importing = null }
        }
    }
    fun importPhoto(uri: Uri) = work { loadPhoto(uri) }
    private suspend fun loadPhoto(uri: Uri) {
        importing = uri
        val layout = access {
            val chosen = WallpaperLayout.photo(it.renderer.assets.importPhoto(uri))
            it.renderer.render(chosen, it.renderer.display(128)).recycle()
            chosen
        }
        update(layout)
    }
    fun save() {
        val edit = draft ?: return
        work {
            saved = access {
                if (edit.mode() == "photo") it.renderer.cachedPhoto(edit)
                it.save(original, edit)
                resultBundle(edit.result(it.renderer.assets))
            }
        }
    }
    var choosing by mutableStateOf(false)
    fun checkPublish() = work {
        access { it.checkSystem() }
        if (draft != original || draft?.mode() == "system") throw HostError("local_required", app.getString(R.string.ui_save_a_local_image_or_gradient_first))
        choosing = true
    }
    fun publish(target: String) = work {
        publishing = true
        published = access { resultBundle(it.publish(original, target)) }
    }
    private fun resultBundle(fields: Map<String, Any?>) = Bundle().apply {
        fields.forEach { (key, value) -> when (value) {
            is Boolean -> putBoolean(key, value)
            is Int -> putInt(key, value)
            is Double -> putDouble(key, value)
            else -> putString(key, value as String?)
        } }
    }
}
