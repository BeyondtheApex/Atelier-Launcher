package dev.flutterlauncher.home

import android.net.Uri
import io.flutter.plugin.common.MethodCall
import java.util.UUID

/** Owned by a preview engine. Dart supplies operation arguments only. */
internal class PreviewContacts(session: String) :
    PreviewFixture(session, "contacts", R.string.preview_contacts_source, mapOf(
        FixtureMode.SAMPLE to R.string.preview_contacts_sample,
        FixtureMode.MANY to R.string.preview_contacts_many,
        FixtureMode.EMPTY to R.string.preview_contacts_empty,
        FixtureMode.DENIED to R.string.preview_contacts_denied,
        FixtureMode.MISSING to R.string.preview_contacts_missing,
        FixtureMode.DEVICE to R.string.preview_contacts_device
    )) {
    private val selections = mutableMapOf<String, SelectedContacts.Selection>()

    override fun invalidate() = selections.clear()

    fun remember(selected: SelectedContacts.Selection): String {
        val prior = selections.entries.firstOrNull { it.value.lookup() == selected.lookup() }?.key
        val key = prior ?: UUID.randomUUID().toString()
        selections[key] = selected
        return key
    }

    fun selected(key: String?): SelectedContacts.Selection =
        selections[key] ?: throw HostError("unavailable", "联系人引用已失效")

    override fun fixture(call: MethodCall): Any? {
        return when (call.method) {
            "contacts.search" -> search(call)
            "contacts.pick" -> {
                if (mode == FixtureMode.EMPTY) throw HostError("cancelled", "模拟通讯录为空")
                remember(SelectedContacts.Selection(Uri.EMPTY, "Preview 001"))
            }
            "contacts.describeSelected" -> mapOf("name" to selected(call.argument("reference")).name())
            "contacts.openSelected" -> { selected(call.argument("reference")); null }
            else -> throw HostError("unavailable", "联系人模拟数据不支持此操作")
        }
    }

    private fun search(call: MethodCall): List<Map<String, Any>> {
        val query = PersonalData.contactQuery(call)
        val limit = PersonalData.limit(call)
        val fields = PersonalData.fields(call, "name", "phone")
        val count = when (mode) {
            FixtureMode.MANY -> 200
            FixtureMode.EMPTY -> 0
            else -> 3
        }
        return (1..count).asSequence().map { it.toString().padStart(3, '0') }
            .filter { "Preview $it".contains(query, ignoreCase = true) }
            .take(limit).map { number ->
                buildMap {
                    if ("name" in fields) put("name", "Preview $number")
                    if ("phone" in fields) put("phone", listOf("202-555-0$number"))
                }
            }.toList()
    }
}
