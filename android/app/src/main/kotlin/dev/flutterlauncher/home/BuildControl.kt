package dev.flutterlauncher.home


/** Per-build cancellation and progress, shared by cache hits and fresh compilations. */
internal class BuildControl(@JvmField val task: String, @JvmField val mode: String,
    private val requestedRevision: String?, private val requestedEntry: String?, private val progress: Progress) {
    fun interface Progress {
        fun changed(stage: String, revision: String?, entry: String?, logId: String?, artifact: String?)
    }

    private var revision: String? = null
    private var entry: String? = null
    private var logId: String? = null
    private var cancelled = false
    private var publishing = false

    @Synchronized fun inputs(entry: String, digest: ByteArray) {
        val actual = BuildManifest.hex(digest)
        if (requestedRevision != null && requestedRevision != actual)
            throw HostError("revision_conflict", "项目修订与请求不同")
        if (requestedEntry != null && requestedEntry != entry)
            throw HostError("entry_conflict", "入口与当前项目声明不同")
        revision = actual
        this.entry = entry
        stage("cache")
    }

    @Synchronized fun stage(name: String) {
        check()
        progress.changed(name, revision, entry, logId, null)
    }

    @Synchronized fun log() { logId = task }

    @Synchronized fun check() {
        if (cancelled) throw HostError("cancelled", "已取消编译")
    }

    @Synchronized fun cancel(): Boolean {
        if (publishing) return false
        cancelled = true
        return true
    }

    @Synchronized fun publishing(artifact: String) {
        if (publishing) return
        check()
        progress.changed("publishing", revision, entry, logId, artifact)
        publishing = true
    }
}
