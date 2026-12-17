package dev.flutterlauncher.home

import android.content.Context
import android.util.Log
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

internal object AccessJournal {
    private val queue: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "host-access-journal") }
    private var connection: AccessStore? = null
    @JvmStatic fun enqueue(work: Runnable) = queue.execute(work)
    @JvmStatic fun writer(context: Context): AccessStore {
        if (connection == null) connection = AccessStore(context.applicationContext)
        return requireNotNull(connection)
    }
    @JvmStatic fun record(context: Context, project: String, scope: String, operation: String, outcome: String, done: Runnable?) {
        enqueue(Runnable {
            try {
                val store = writer(context)
                try { store.record(project, operation, outcome, null, scope) }
                catch (failure: RuntimeException) {
                    Log.e("LauncherAccess", "无法写入访问审计", failure)
                    store.writableDatabase.execSQL(
                        "INSERT INTO effect_requests(project,profile,request,operation,fingerprint,time,outcome,audit_state,automatic) VALUES(?,?,?,?,?,?,?,'failed',1)",
                        arrayOf<Any?>(project, scope, UUID.randomUUID().toString(), operation, "", System.currentTimeMillis(), outcome))
                }
            } catch (failure: RuntimeException) { Log.e("LauncherAccess", "无法保存访问记录状态", failure) }
            finally { done?.run() }
        })
    }
}
