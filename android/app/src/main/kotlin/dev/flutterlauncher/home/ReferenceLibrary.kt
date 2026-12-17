package dev.flutterlauncher.home

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/** Only the native control panel can replace the reference used by managed chats. */
internal object ReferenceLibrary {
    private const val ASSET = "project-reference.pack"
    private const val MAX_BYTES = 256L * 1024 * 1024
    private val lock = Any()
    private val importLock = Any()
    data class Info(val name: String?, val version: String, val bytes: Long, val files: Long)
    private fun folder(context: Context) = File(context.noBackupFilesDir, "code-reference").apply { mkdirs() }
    private fun prefs(context: Context) = context.getSharedPreferences("code-reference", Context.MODE_PRIVATE)
    private fun open(file: File) = SQLiteDatabase.openDatabase(file.path, null,
        SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)

    private fun copy(input: InputStream, destination: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        input.use { source -> destination.outputStream().use { out ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = source.read(buffer)
                if (n < 0) break
                bytes += n
                require(bytes <= MAX_BYTES) { "Reference exceeds 256 MiB" }
                out.write(buffer, 0, n)
                digest.update(buffer, 0, n)
            }
            out.fd.sync()
        } }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun bundled(context: Context): Pair<File, String> {
        val hash = context.assets.open("project-reference.sha256").bufferedReader().use { it.readText().trim() }
        require(hash.matches(Regex("[0-9a-f]{64}")))
        val dir = File(context.cacheDir, "code-reference").apply { mkdirs() }
        val file = File(dir, hash + ".sqlite")
        if (!file.exists()) {
            val tmp = File.createTempFile("builtin-", ".tmp", dir)
            try {
                require(copy(GZIPInputStream(context.assets.open(ASSET)), tmp) == hash)
                Os.rename(tmp.path, file.path)
                dir.listFiles()?.filter { it != file }?.forEach { it.delete() }
            } finally { tmp.delete() }
        }
        return file to hash
    }

    fun <T> access(context: Context, action: (SQLiteDatabase, String, File) -> T): T = synchronized(lock) {
        val active = prefs(context).getString("active", null)
        val (file, version) = if (active != null) File(folder(context), active + ".sqlite") to active else bundled(context)
        open(file).use { db -> action(db, version, file) }
    }

    fun info(context: Context) = access(context) { db, version, file ->
        val count = db.rawQuery("select count(*) from file", null).use { it.moveToFirst(); it.getLong(0) }
        Info(prefs(context).getString("name", null), version, file.length(), count)
    }

    private fun schema(db: SQLiteDatabase) = db.rawQuery(
        "select type,substr(name,1,128),substr(sql,1,4096),length(sql) from sqlite_master where substr(name,1,7) <> 'sqlite_' order by type,name limit 96", null
    ).use { c -> buildList { while (c.moveToNext()) add(listOf(c.getString(0), c.getString(1), c.getString(2), c.getString(3))) } }

    fun install(context: Context, uri: Uri) = synchronized(importLock) {
        val resolver = context.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }?.take(160) ?: "reference.sqlite"
        val dir = folder(context)
        val tmp = File.createTempFile("import-", ".tmp", dir)
        try {
            val hash = copy(requireNotNull(resolver.openInputStream(uri)), tmp)
            val expected = synchronized(lock) { open(bundled(context).first).use(::schema) }
            open(tmp).use { db ->
                require(db.version == 2 && schema(db) == expected) { "Unsupported reference schema" }
                require(db.rawQuery("PRAGMA quick_check(1)", null).use { it.moveToFirst() && it.getString(0) == "ok" }) { "Damaged reference database" }
                require(db.rawQuery("select count(*),min(raw_bytes),max(raw_bytes),max(length(body)) from file", null).use {
                    it.moveToFirst() && it.getLong(0) > 0 && it.getLong(1) >= 0 && it.getLong(2) <= 8 * 1024 * 1024 && it.getLong(3) <= 1500000
                }) { "Unsupported source size" }
            }
            synchronized(lock) {
                val file = File(dir, hash + ".sqlite")
                Os.rename(tmp.path, file.path)
                check(prefs(context).edit().putString("active", hash).putString("name", name).commit())
                dir.listFiles()?.filter { it.extension == "sqlite" && it != file }?.forEach { it.delete() }
            }
        } finally { tmp.delete() }
    }

    fun reset(context: Context) = synchronized(importLock) { synchronized(lock) {
        check(prefs(context).edit().clear().commit())
        folder(context).listFiles()?.forEach { it.delete() }
    } }
}

