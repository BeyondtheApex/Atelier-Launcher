package dev.flutterlauncher.home

import android.app.Activity
import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

internal data class ShellOrigin(val project: String, val name: String, val profile: String, val slot: String, val profileName: String) {
    val preview get() = slot.isNotEmpty()
    val mode get() = if (slot.startsWith("jit")) "JIT" else "AOT"
    fun description(context: Context) = listOf(name, if (preview) slot.uppercase() else context.getString(R.string.origin_desktop),
        profileName).filter { it.isNotEmpty() }.joinToString(" · ")

    companion object {
        @JvmStatic fun slot(info: ActivityManager.RecentTaskInfo?): String = when ((info?.baseActivity ?: info?.baseIntent?.component)?.className) {
            JitPreparationActivity::class.java.name -> "jit"
            SecondJitPreparationActivity::class.java.name -> "jit2"
            AotPreviewActivity::class.java.name -> "aot"
            SecondAotPreviewActivity::class.java.name -> "aot2"
            else -> ""
        }
        fun previewProject(info: ActivityManager.RecentTaskInfo?, store: ProfileStore): String? {
            val intent = info?.baseIntent ?: return null
            intent.getStringExtra("project")?.let { return it }
            val draft = intent.getStringExtra("draft") ?: return null
            return store.readableDatabase.rawQuery("SELECT project FROM profiles WHERE id=?",arrayOf(draft)).use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }
        fun read(activity: Activity, store: ProfileStore): ShellOrigin {
            val task = activity.getSystemService(ActivityManager::class.java).appTasks.firstOrNull { it.taskInfo?.id == activity.taskId }
            val info = task?.taskInfo
            val rootPreview = activity is JitPreparationActivity || activity is AotPreviewActivity
            val ownIntent = activity.intent.takeIf { rootPreview }
            val slot = ownIntent?.getStringExtra("previewSlot") ?: slot(info)
            val desktop = DesktopDeployment.active(store.readableDatabase)
            val draft = ownIntent?.getStringExtra("draft") ?: info?.baseIntent?.getStringExtra("draft")
            val project = ownIntent?.getStringExtra(AotPreviewActivity.PROJECT)
                ?: if (slot.isEmpty()) desktop.project() else previewProject(info, store) ?: desktop.project()
            val name = if (project == ProfileStore.BUILTIN) activity.getString(R.string.ui_built_in_portrait_desktop)
                else runCatching { ShellProjects(activity).get(project).name() }.getOrDefault(project)
            val profile = if (slot.isEmpty()) desktop.profile() else draft.orEmpty()
            val profileName = store.readableDatabase.rawQuery("SELECT id,name FROM profiles WHERE id=COALESCE((SELECT source FROM previews WHERE draft=?),?)",
                arrayOf(profile,profile)).use {
                if (it.moveToFirst()) ProfileStore.Profile(it.getString(0),it.getString(1)).displayName(activity) else profile
            }
            return ShellOrigin(project, name, profile, slot, profileName)
        }
    }
}

internal enum class IconMask(val label: Int) {
    SQUARE(R.string.icon_square), ROUND_RECT(R.string.icon_round_rect), CIRCLE(R.string.icon_circle), SYSTEM(R.string.icon_system_shape)
}

internal data class IconCrop(val mask: IconMask = IconMask.SQUARE, val zoom: Float = 1f,
                             val panX: Float = 0f, val panY: Float = 0f) {
    init { require(zoom in 1f..3f && panX in -1f..1f && panY in -1f..1f) }
}

internal data class StudioArt(val name: String, val layers: List<Bitmap>, val colors: List<Int?>,
                              val crop: IconCrop = IconCrop()) {
    fun bitmap(): Bitmap {
        val result = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val edge = SIZE * crop.zoom
        val margin = (edge - SIZE) * .5f
        val left = margin * (crop.panX - 1f)
        val top = margin * (crop.panY - 1f)
        val target = RectF(left, top, left + edge, top + edge)
        layers.forEachIndexed { i, layer ->
            paint.colorFilter = colors[i]?.let { PorterDuffColorFilter(it, PorterDuff.Mode.SRC_IN) }
            canvas.drawBitmap(layer, null, target, paint)
        }
        if (crop.mask == IconMask.SQUARE) return result
        val path = when (crop.mask) {
            IconMask.SYSTEM -> AdaptiveIconDrawable(ColorDrawable(), ColorDrawable()).apply {
                setBounds(0, 0, SIZE, SIZE)
            }.iconMask
            else -> Path().apply {
                val radius = SIZE * if (crop.mask == IconMask.CIRCLE) .5f else .22f
                addRoundRect(0f, 0f, SIZE.toFloat(), SIZE.toFloat(), radius, radius, Path.Direction.CW)
            }
        }
        paint.colorFilter = null
        paint.shader = BitmapShader(result, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        return Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888).also { Canvas(it).drawPath(path, paint) }
    }

    fun bytes(): ByteArray = ByteArrayOutputStream().use { output ->
        DataOutputStream(output).use { data ->
            data.writeUTF(name)
            data.writeInt(layers.size)
            layers.forEachIndexed { i, layer ->
                val png = ByteArrayOutputStream().also { check(layer.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
                data.writeInt(png.size)
                data.write(png)
                data.writeBoolean(colors[i] != null)
                colors[i]?.let(data::writeInt)
            }
            data.writeUTF(crop.mask.name)
            data.writeFloat(crop.zoom)
            data.writeFloat(crop.panX)
            data.writeFloat(crop.panY)
        }
        output.toByteArray()
    }

    companion object {
        const val SIZE = 120
        private const val SOURCE_SIZE = 192
        private fun raster(drawable: Drawable?): Bitmap {
            val bitmap = Bitmap.createBitmap(SOURCE_SIZE, SOURCE_SIZE, Bitmap.Config.ARGB_8888)
            if (drawable == null) return bitmap
            val previous = drawable.copyBounds()
            val w = drawable.intrinsicWidth
            val h = drawable.intrinsicHeight
            val width = if (w > 0 && h > w) (SOURCE_SIZE.toFloat() * w / h).toInt().coerceAtLeast(1) else SOURCE_SIZE
            val height = if (h > 0 && w > h) (SOURCE_SIZE.toFloat() * h / w).toInt().coerceAtLeast(1) else SOURCE_SIZE
            val x = (SOURCE_SIZE - width) / 2
            val y = (SOURCE_SIZE - height) / 2
            try {
                drawable.setBounds(x, y, x + width, y + height)
                drawable.draw(Canvas(bitmap))
            } finally { drawable.bounds = previous }
            return bitmap
        }
        fun from(name: String, source: Drawable): StudioArt {
            val d = source.mutate()
            val layers = when {
                d is AdaptiveIconDrawable -> listOf(raster(d.background), raster(d.foreground))
                d is LayerDrawable && d.numberOfLayers in 2..8 -> {
                    val alpha = List(d.numberOfLayers) { d.getDrawable(it).alpha }
                    try { List(d.numberOfLayers) { i ->
                        alpha.forEachIndexed { n, a -> d.getDrawable(n).alpha = if (n == i) a else 0 }
                        raster(d)
                    } } finally { alpha.forEachIndexed { i, a -> d.getDrawable(i).alpha = a } }
                }
                else -> listOf(raster(d))
            }
            return StudioArt(name, layers, List(layers.size) { null })
        }
        fun decode(bytes: ByteArray): StudioArt = DataInputStream(ByteArrayInputStream(bytes)).use { data ->
            val name = data.readUTF()
            val colors = mutableListOf<Int?>()
            val layers = List(data.readInt().also { require(it in 1..8) }) {
                val png = ByteArray(data.readInt().also { require(it in 1..196608) }).also(data::readFully)
                colors += if (data.readBoolean()) data.readInt() else null
                requireNotNull(BitmapFactory.decodeByteArray(png, 0, png.size))
            }
            // Original blobs end after the last layer and already contain the old mask.
            val crop = if (data.available() == 0) IconCrop() else IconCrop(IconMask.valueOf(data.readUTF()),
                data.readFloat(), data.readFloat(), data.readFloat())
            StudioArt(name, layers, colors, crop)
        }
    }
}

internal object StudioSettings {
    const val AGENT = "@agent"
    const val CHANGED = "dev.flutterlauncher.home.STUDIO_SETTINGS_CHANGED"
    const val LAUNCH_ICON = "dev.flutterlauncher.home.previewIcon"
    const val LAUNCH_LABEL = "dev.flutterlauncher.home.previewLabel"

    // Prepare the first Recents description in the launch worker, before the new task is visible.
    @JvmStatic fun attachPreviewIdentity(intent: Intent, store: ProfileStore, project: String) {
        val image = art(store, project)?.bitmap() ?: return
        val label = if (project == ProfileStore.BUILTIN) store.context().getString(R.string.ui_built_in_portrait_desktop)
            else ShellProjects(store.context()).get(project).name()
        intent.putExtra(LAUNCH_LABEL, label)
        intent.putExtra(LAUNCH_ICON, ByteArrayOutputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            it.toByteArray()
        })
    }
    @JvmStatic fun create(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE studio_settings(project TEXT PRIMARY KEY, preview INTEGER, desktop INTEGER, art BLOB, remote TEXT)")
    }

    fun enabled(store: ProfileStore, project: String, preview: Boolean): Boolean =
        store.readableDatabase.query("studio_settings", arrayOf(if (preview) "preview" else "desktop"), "project=?",
            arrayOf(project), null, null, null).use {
            if (it.moveToFirst() && !it.isNull(0)) it.getInt(0) != 0 else !File(store.context().noBackupFilesDir, "agent-button-hidden").exists()
        }

    // A fresh authorization invalidates every handle from a previous grant.
    fun remoteGrant(db: SQLiteDatabase, project: String): String? =
        db.rawQuery("SELECT remote FROM studio_settings WHERE project=?", arrayOf(project)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    fun grantRemote(db: SQLiteDatabase, project: String) {
        ProjectRemoval.requireAvailable(db, project)
        db.execSQL("INSERT OR IGNORE INTO studio_settings(project) VALUES(?)", arrayOf(project))
        db.execSQL("UPDATE studio_settings SET remote=? WHERE project=? AND remote IS NULL",
            arrayOf(java.util.UUID.randomUUID().toString(), project))
    }

    fun setRemote(context: Context, project: String, enabled: Boolean) {
        require(project != ProfileStore.BUILTIN)
        write(context, project, ContentValues().apply {
            if (enabled) put("remote", java.util.UUID.randomUUID().toString()) else putNull("remote")
        })
        LauncherLink.disconnectProject(project)
    }

    fun art(store: ProfileStore, key: String): StudioArt? =
        store.readableDatabase.query("studio_settings", arrayOf("art"), "project=?", arrayOf(key), null, null, null).use {
            if (it.moveToFirst() && !it.isNull(0)) StudioArt.decode(it.getBlob(0)) else null
        }

    private fun write(context: Context, project: String, values: ContentValues) {
        ProfileStore(context).use { store ->
            val db = store.writableDatabase
            db.beginTransactionNonExclusive()
            try {
                ProjectRemoval.requireAvailable(db, project)
                db.execSQL("INSERT OR IGNORE INTO studio_settings(project) VALUES(?)", arrayOf(project))
                db.update("studio_settings", values, "project=?", arrayOf(project))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        context.sendBroadcast(Intent(CHANGED).setPackage(context.packageName))
    }

    @JvmStatic fun addIconUsage(context: Context, store: ProfileStore, sample: ResourceSnapshot) {
        store.readableDatabase.rawQuery("SELECT project,length(art) FROM studio_settings WHERE art IS NOT NULL",null).use { rows ->
            while (rows.moveToNext()) {
                val project = rows.getString(0)
                val label = context.getString(if (project == AGENT) R.string.agent_icon else R.string.project_icon)
                sample.iconUsage.add(ResourceSnapshot.IconUsage(project, "", label, false, label, 1, rows.getLong(1)))
            }
        }
    }

    fun setEnabled(context: Context, project: String, preview: Boolean, enabled: Boolean) =
        write(context, project, ContentValues().apply { put(if (preview) "preview" else "desktop", enabled) })

    fun setArt(context: Context, project: String, art: StudioArt?) =
        write(context, project, ContentValues().apply { if (art == null) putNull("art") else put("art", art.bytes()) })
}
