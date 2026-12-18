package dev.flutterlauncher.home

import androidx.compose.runtime.*
import io.flutter.plugin.common.MethodCall
import java.util.Locale

internal enum class FixtureMode {
    SAMPLE, MANY, EMPTY, DENIED, MISSING, SLOW, TIMEOUT, INTERRUPTED, DEVICE
}

/** The host chooses the source. Arguments and request IDs supplied by Dart cannot select it. */
internal abstract class PreviewFixture(
    private val session: String,
    private val category: String,
    val title: Int,
    private val labels: Map<FixtureMode, Int>
) {
    var mode by mutableStateOf(FixtureMode.SAMPLE)
        private set
    private var generation = 0
    val simulated get() = mode != FixtureMode.DEVICE
    val scope get() = "preview.$category/$session/$generation/${mode.name.lowercase(Locale.ROOT)}"

    val modes = labels + mapOf(FixtureMode.SLOW to R.string.preview_fixture_slow,
        FixtureMode.TIMEOUT to R.string.preview_fixture_timeout, FixtureMode.INTERRUPTED to R.string.preview_fixture_interrupted)
    val currentLabel get() = modes.getValue(mode)

    fun select(next: FixtureMode) {
        require(next in modes)
        if (mode == next) return
        invalidate()
        generation++
        mode = next
        onSelected()
    }

    protected open fun invalidate() {}
    protected open fun onSelected() {}

    fun applies(call: MethodCall): Boolean {
        val target = when (call.method) {
            "access.status", "access.request", "access.openSettings" -> call.argument<Any>("operation") as? String
            else -> call.method
        }
        return target?.startsWith("$category.") == true
    }

    fun invoke(call: MethodCall, capabilities: ShellCapabilities, operations: HostOperations): Any? {
        if (call.method.startsWith("access.")) {
            val target = requireNotNull(call.argument<String>("operation"))
            val permission = operations.describe(target)["permission"]
            val declared = capabilities.allows(target)
            if (!declared && call.method != "access.status") throw HostError("undeclared", "项目未声明 $target")
            if (call.method == "access.openSettings") throw HostError("not_required", "模拟数据无需系统设置")
            val system = when {
                permission == null -> "not_required"
                mode == FixtureMode.DENIED -> "settings_required"
                else -> "granted"
            }
            return mapOf("operation" to target, "permission" to permission, "declared" to declared, "system" to system)
        }
        requireAvailable()
        // Query work runs on the Binder worker. Subscription registration also uses
        // requireAvailable on the main thread and must stay non-blocking.
        if (mode == FixtureMode.SLOW) android.os.SystemClock.sleep(250)
        return fixture(call)
    }

    fun requireAvailable() {
        if (mode == FixtureMode.DENIED) throw HostError("permission_missing", "模拟数据源已拒绝访问")
        if (mode == FixtureMode.MISSING) throw HostError("unavailable", "模拟数据源不可用")
        if (mode == FixtureMode.TIMEOUT) throw HostError("timeout", "模拟数据源请求超时")
        if (mode == FixtureMode.INTERRUPTED) throw HostError("cancelled", "模拟数据源已中断")
    }

    protected abstract fun fixture(call: MethodCall): Any?
}
