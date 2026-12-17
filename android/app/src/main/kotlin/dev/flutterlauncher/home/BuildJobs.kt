package dev.flutterlauncher.home

import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteOpenHelper
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The manager owns the job journal. Compilation can outlive the requesting window. */
internal class BuildJobs private constructor(private val context: Context) :
    SQLiteOpenHelper(context, File(context.noBackupFilesDir, "build-jobs.sqlite").path, null, 3), Closeable {
    companion object {
        private var instance: BuildJobs? = null
        @JvmStatic @Synchronized fun get(context: Context): BuildJobs =
            instance ?: BuildJobs(context.applicationContext).also { instance = it }
    }

    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val active = mutableMapOf<String, BuildControl>()
    private val pending = mutableMapOf<String, Outcome>()
    private val reserve = File(context.noBackupFilesDir, "build-jobs.reserve")
    private var retrySeconds = 0

    init {
        setWriteAheadLoggingEnabled(true)
        val db = writableDatabase
        // The process can die after publishing a directory but before updating SQLite.
        db.rawQuery("SELECT task,project,mode,COALESCE(publishing_id,task) FROM jobs WHERE state='running' AND stage='publishing'", null).use { rows ->
            while (rows.moveToNext()) {
                val mode = rows.getString(2)
                val artifact = rows.getString(3)
                val directory = context.filesDir.toPath().resolve(if (mode == "jit") "jit-builds" else "builds")
                    .resolve(rows.getString(1)).resolve(artifact)
                if (BuildManifest.candidate(directory, mode))
                    db.execSQL("UPDATE jobs SET state='done',artifact=? WHERE task=?", arrayOf(artifact, rows.getString(0)))
            }
        }
        db.execSQL("UPDATE jobs SET state='interrupted',error='process_ended' WHERE state IN ('queued','running')")
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE jobs(task TEXT PRIMARY KEY, project TEXT NOT NULL, request TEXT NOT NULL," +
            " mode TEXT NOT NULL, expected TEXT, entry TEXT, state TEXT NOT NULL, stage TEXT NOT NULL," +
            " revision TEXT, log TEXT, artifact TEXT, error TEXT, message TEXT, actual_entry TEXT," +
            " publishing_id TEXT, UNIQUE(project,request))")
        db.execSQL("CREATE INDEX by_project ON jobs(project)")
        createEvents(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, before: Int, after: Int) {
        if (before == 1) {
            createEvents(db)
            db.execSQL("INSERT INTO transitions(task,time,state,stage) SELECT task,0,state,stage FROM jobs")
        }
        if (before <= 2) {
            db.execSQL("ALTER TABLE jobs ADD COLUMN actual_entry TEXT")
            db.execSQL("ALTER TABLE jobs ADD COLUMN publishing_id TEXT")
        }
    }

    private fun createEvents(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE transitions(id INTEGER PRIMARY KEY,task TEXT NOT NULL,time INTEGER NOT NULL,state TEXT NOT NULL,stage TEXT NOT NULL)")
        db.execSQL("CREATE INDEX transitions_by_task ON transitions(task,id)")
        val record = " BEGIN INSERT INTO transitions(task,time,state,stage) VALUES(NEW.task," +
            "CAST(strftime('%s','now') AS INTEGER)*1000,NEW.state,NEW.stage); END"
        db.execSQL("CREATE TRIGGER job_started AFTER INSERT ON jobs$record")
        db.execSQL("CREATE TRIGGER job_changed AFTER UPDATE OF state,stage ON jobs WHEN OLD.stage<>NEW.stage OR OLD.state<>NEW.state$record")
    }

    fun hasPending(project: String) = DatabaseUtils.longForQuery(readableDatabase,
        "SELECT EXISTS(SELECT 1 FROM jobs WHERE project=? AND state IN ('queued','running'))", arrayOf(project)) != 0L

    @Synchronized fun forgetRetired(project: String) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            db.execSQL("DELETE FROM transitions WHERE task IN (SELECT task FROM jobs WHERE project=?)", arrayOf(project))
            db.delete("jobs", "project=?", arrayOf(project))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun start(project: String, call: ProjectOperation) = start(project, call.argument("requestId"), call.argument("mode"),
        call.argument("revision"), call.argument("entry"))

    @Synchronized fun start(project: String, request: String?, requestedMode: String?, expected: String?, entry: String?): Map<String, Any> {
        val mode = requestedMode ?: "aot"
        if (request == null || !request.matches(Regex("[a-zA-Z0-9_-]{1,128}")) || mode !in setOf("jit", "aot") ||
            (expected != null && !expected.matches(Regex("[a-f0-9]{64}"))))
            throw HostError("invalid_argument", "构建请求 ID、修订或模式无效")
        val db = writableDatabase
        db.rawQuery("SELECT task,mode,expected,entry FROM jobs WHERE project=? AND request=?", arrayOf(project, request)).use { row ->
            if (row.moveToFirst()) {
                if (mode != row.getString(1) || expected != row.getString(2) || entry != row.getString(3))
                    throw HostError("request_conflict", "请求 ID 已用于不同的构建参数")
                return status(project, row.getString(0))
            }
        }
        if (pending.isNotEmpty()) throw HostError("storage_full", "请释放空间，以便保存已结束的任务")
        if (active.size >= 16) throw HostError("busy", "构建队列已满")
        if (project == ProfileStore.BUILTIN) throw HostError("workspace_missing", "请先复制内置项目")
        ProfileStore(context).use { ProjectRemoval.requireAvailable(it.readableDatabase, project) }
        val shell = ShellProjects(context).get(project)
        val task = UUID.randomUUID().toString()
        prepareReserve()
        db.execSQL("INSERT INTO jobs(task,project,request,mode,expected,entry,state,stage) VALUES(?,?,?,?,?,?,'queued','queued')",
            arrayOf(task, project, request, mode, expected, entry))
        val control = BuildControl(task, mode, expected, entry) { stage, revision, actualEntry, log, artifact ->
            db.execSQL("UPDATE jobs SET state='running',stage=?,revision=?,actual_entry=?,log=?,publishing_id=? WHERE task=?",
                arrayOf(stage, revision, actualEntry, log, artifact, task))
        }
        active[task] = control
        worker.execute { run(shell, control) }
        return status(project, task)
    }

    private data class Outcome(val state: String, val artifact: String?, val error: String?, val message: String?) {
        fun write(db: SQLiteDatabase, task: String) {
            db.execSQL("UPDATE jobs SET state=?,artifact=?,error=?,message=? WHERE task=?", arrayOf(state, artifact, error, message, task))
        }
    }

    private fun run(shell: ShellProjects.Project, control: BuildControl) {
        var outcome = Outcome("failed", null, null, null)
        try {
            control.check()
            val build = ProjectCompiler(context).compile(shell, control)
            outcome = Outcome("done", build.id(), null, null)
        } catch (failure: Exception) {
            val code = if (HostError.storageFull(failure)) "storage_full" else (failure as? HostError)?.code ?: "build_failed"
            outcome = Outcome("failed", null, code, failure.message?.take(4096))
        } finally {
            synchronized(this) {
                try { control.check() } catch (cancelled: HostError) { outcome = outcome.copy(state = "cancelled", error = cancelled.code) }
                active.remove(control.task)
                pending[control.task] = outcome
                flushOutcomes()
            }
        }
    }

    private fun prepareReserve() {
        if (reserve.length() >= 131072) return
        try {
            RandomAccessFile(reserve, "rw").use { Os.posix_fallocate(it.fd, 0, 131072) }
        } catch (failure: ErrnoException) {
            if (HostError.storageFull(failure)) throw HostError("storage_full", "没有足够的空间记录构建结果")
            if (failure.errno != OsConstants.EOPNOTSUPP) throw failure
            reserve.outputStream().use { it.write(ByteArray(131072)) }
        }
    }

    private fun flushOutcomes() {
        val rows = pending.iterator()
        while (rows.hasNext()) {
            val (task, outcome) = rows.next()
            try {
                try { outcome.write(writableDatabase, task) } catch (full: SQLiteFullException) {
                    if (!reserve.delete()) throw full
                    outcome.write(writableDatabase, task)
                }
                rows.remove()
            } catch (_: SQLiteFullException) {
                if (retrySeconds == 0) scheduleRetry(1)
                return
            }
        }
    }

    private fun scheduleRetry(delay: Int) {
        retrySeconds = delay
        worker.schedule({
            synchronized(this) {
                flushOutcomes()
                if (pending.isNotEmpty()) scheduleRetry(minOf(60, delay * 2)) else retrySeconds = 0
            }
        }, delay.toLong(), TimeUnit.SECONDS)
    }

    @Synchronized fun cancel(project: String, task: String?): Map<String, Any> {
        status(project, task)
        if (active[task]?.cancel() == true)
            writableDatabase.execSQL("UPDATE jobs SET stage='cancelling' WHERE task=?", arrayOf(task))
        return status(project, task)
    }

    @Synchronized fun status(project: String, task: String?): MutableMap<String, Any> {
        if (task == null) throw HostError("task_missing", "项目没有此构建任务")
        return readableDatabase.rawQuery("SELECT task,request AS requestId,mode,state,stage,revision,log,artifact,error,message," +
            "COALESCE(actual_entry,entry) AS entry FROM jobs WHERE project=? AND task=?", arrayOf(project, task)).use { row ->
            if (!row.moveToFirst()) throw HostError("task_missing", "项目没有此构建任务")
            val result = linkedMapOf<String, Any>()
            for (i in 0 until row.columnCount) if (!row.isNull(i)) result[row.getColumnName(i)] = row.getString(i)
            pending[task]?.let { outcome ->
                result["state"] = outcome.state
                outcome.error?.let { result["error"] = it }
                outcome.message?.let { result["message"] = it }
                outcome.artifact?.let { result["artifact"] = it }
            }
            result
        }
    }

    data class HistoryEntry(val id: String, val mode: String, val time: Long, val state: String, val artifact: String?)

    fun history(project: String): List<HistoryEntry> = readableDatabase.rawQuery(
        "SELECT j.task,j.mode,(SELECT MIN(time) FROM transitions WHERE task=j.task),j.state,j.artifact " +
            "FROM jobs j WHERE j.project=? ORDER BY j.rowid DESC", arrayOf(project)).use { rows ->
        buildList { while (rows.moveToNext()) add(HistoryEntry(rows.getString(0), rows.getString(1), rows.getLong(2), rows.getString(3), rows.getString(4))) }
    }

    fun latest(project: String): Map<String, Any>? = readableDatabase.rawQuery(
        "SELECT task FROM jobs WHERE project=? ORDER BY rowid DESC LIMIT 1", arrayOf(project)).use { row ->
        if (row.moveToFirst()) status(project, row.getString(0)) else null
    }

    fun events(project: String, call: ProjectOperation) = events(project, call.argument("task"), call.argument<Number>("after")?.toLong() ?: 0,
        call.argument<Number>("afterEvent")?.toLong() ?: 0, call.argument<Number>("limit")?.toLong() ?: 16384)

    fun events(project: String, task: String?, cursor: Long, afterEvent: Long, size: Long): Map<String, Any> {
        val result = status(project, task)
        if (cursor < 0 || afterEvent < 0 || size !in 4L..65536L) throw HostError("invalid_argument", "构建日志游标或页大小无效")
        var eventCursor = afterEvent
        val changes = mutableListOf<Map<String, Any>>()
        readableDatabase.rawQuery("SELECT id,time,state,stage FROM transitions WHERE task=? AND id>? ORDER BY id LIMIT 32",
            arrayOf(task, eventCursor.toString())).use { rows ->
            while (rows.moveToNext()) {
                eventCursor = rows.getLong(0)
                changes.add(mapOf("id" to eventCursor, "timeMs" to rows.getLong(1), "state" to rows.getString(2), "stage" to rows.getString(3)))
            }
        }
        result["events"] = changes
        result["eventCursor"] = eventCursor
        val log = result["log"] as? String
        if (log != null) result.putAll(ProjectLogs(context, project).read(log, cursor, size, 0))
        else {
            if (cursor != 0L) throw HostError("invalid_argument", "当前任务尚无日志")
            result["cursor"] = 0
            result["text"] = ""
            result["more"] = false
        }
        return result
    }
}
