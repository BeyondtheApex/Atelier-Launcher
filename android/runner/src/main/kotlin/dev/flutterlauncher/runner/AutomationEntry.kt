package dev.flutterlauncher.runner

import android.content.Context
import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.Path

/** Generate a separate library so project files and hot reload URIs stay unchanged. */
internal fun automationEntry(context: Context, work: Path, uri: String, targets: JSONObject): Path {
    val source = work.resolve("launcher_automation.dart")
    context.assets.open("launcher_automation.dart").use { Files.copy(it, source) }
    val names = targets.keys().asSequence().map { targets.getString(it) }.toSet() + "main"
    val code = buildString {
        appendLine("import '${uri.replace("'", "%27").replace("$", "%24")}' as program;")
        appendLine("import 'launcher_automation.dart' as automation;")
        appendLine("import 'dart:async' as async;")
        appendLine("import 'package:flutter/widgets.dart' as widgets;")
        val wallpaper = targets.optString("wallpaper")
        if (wallpaper.isNotEmpty()) {
            // A standalone runApp need not have a WidgetsApp to supply text direction.
            appendLine("class _WallpaperBinding extends widgets.WidgetsFlutterBinding {")
            appendLine("  @override widgets.Widget wrapWithDefaultView(widgets.Widget child) =>")
            appendLine("    super.wrapWithDefaultView(widgets.Directionality(textDirection: widgets.TextDirection.ltr, child: child));")
            appendLine("}")
        }
        for (name in names) {
            val input = if (name == "main") "List<String> args" else ""
            appendLine("@pragma('vm:entry-point') void $name($input) {")
            if (name == wallpaper) appendLine("  _WallpaperBinding();")
            appendLine("  async.scheduleMicrotask(() {")
            appendLine("    widgets.WidgetsFlutterBinding.ensureInitialized();")
            appendLine("    automation.LauncherAutomation().install();")
            appendLine("  });")
            if (name == "main") {
                appendLine("  final Function entry = program.main;")
                appendLine("  Function.apply(entry, entry is Function(List<String>) ? [args] : []);")
            } else appendLine("  program.$name();")
            appendLine("}")
        }
    }
    return Files.write(work.resolve("launcher_entry.dart"), code.toByteArray())
}
