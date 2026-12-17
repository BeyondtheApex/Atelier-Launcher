package dev.flutterlauncher.home

import android.os.Bundle
import androidx.compose.runtime.*

internal class IconForm {
    var dialog by mutableStateOf("")
    var source by mutableStateOf("")
    var entrySet by mutableStateOf("")
    var entryPackage by mutableStateOf("")
    var set by mutableStateOf("")
    var pkg by mutableStateOf("")
    var json by mutableStateOf(SAMPLE)
    var revision by mutableStateOf("")
    var op by mutableStateOf("")
    private var initialized = false
    fun edit(collection: String, app: String, text: String, version: String) {
        set = collection
        pkg = app
        json = text
        revision = version
        dialog = "edit"
    }
    fun save() = Bundle().apply {
        putString("dialog", dialog)
        putString("source", source)
        putString("entrySet", entrySet)
        putString("entryPackage", entryPackage)
        putString("set", set)
        putString("pkg", pkg)
        putString("json", json)
        putString("revision", revision)
        putString("op", op)
    }
    fun restore(state: Bundle?) {
        if (initialized) return
        initialized = true
        if (state == null) return
        dialog = state.getString("dialog").orEmpty()
        source = state.getString("source").orEmpty()
        entrySet = state.getString("entrySet").orEmpty()
        entryPackage = state.getString("entryPackage").orEmpty()
        set = state.getString("set").orEmpty()
        pkg = state.getString("pkg").orEmpty()
        json = state.getString("json", SAMPLE)
        revision = state.getString("revision").orEmpty()
        op = state.getString("op").orEmpty()
    }
    companion object {
        const val SAMPLE = """{"foreground":[{"d":"M54 28L80 54L54 80L28 54Z","fill":"#388F80"}]}"""
    }
}
