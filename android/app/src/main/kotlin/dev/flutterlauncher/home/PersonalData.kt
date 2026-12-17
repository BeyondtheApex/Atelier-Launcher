package dev.flutterlauncher.home

import android.content.ContentResolver
import android.content.ContentUris
import android.database.Cursor
import android.net.Uri
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Instances
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.CommonDataKinds.Phone
import io.flutter.plugin.common.MethodCall
import org.json.JSONArray

/** Bounded queries for explicitly requested fields. Provider calls run off the UI thread. */
internal class PersonalData(private val resolver: ContentResolver) {
    private fun query(uri: Uri, columns: List<String>, selection: String?, args: List<String>?, order: String): Cursor =
        resolver.query(uri, columns.toTypedArray(), selection, args?.toTypedArray(), order)
            ?: throw HostError("unavailable", "系统数据提供方不可用")

    fun calendars(namespace: String): List<Map<String, Any?>> {
        val columns = listOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.ACCOUNT_NAME,
            Calendars.ACCOUNT_TYPE, Calendars._SYNC_ID)
        return query(Calendars.CONTENT_URI, columns, "${Calendars.VISIBLE}=1", null, Calendars._ID).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val identity = JSONArray(listOf(namespace, rows.getString(0), rows.getString(2),
                        rows.getString(3), rows.getString(4)))
                    add(mapOf("id" to rows.getLong(0), "name" to rows.getString(1),
                        "reference" to WorkspaceFiles.revision(identity.toString().toByteArray())))
                }
            }
        }
    }

    class EventQuery(call: MethodCall) {
        val ids = requireNotNull(call.argument<List<Number>>("calendarIds")).map(Number::toLong)
        val start = requireNotNull(call.argument<Number>("startMs")).toLong()
        val end = requireNotNull(call.argument<Number>("endMs")).toLong()
        val allStart = call.argument<Number>("allDayStartMs")?.toLong()
        val allEnd = call.argument<Number>("allDayEndMs")?.toLong()
        val limit = limit(call)
        val fields = fields(call, "title", "location", "allDay")
        val first = minOf(start, allStart ?: start)
        val last = maxOf(end, allEnd ?: end)

        init {
            if (ids.size !in 1..64 || start < 0 || end <= start || end - start > 366L * 86400000)
                throw HostError("invalid_argument", "请选择 1 至 64 个日历和一年以内的时间范围")
            if (allStart != null || allEnd != null) {
                if (allStart == null || allEnd == null || allStart < 0 || allEnd <= allStart)
                    throw HostError("invalid_argument", "请提供完整的全天日程时间范围")
                if (last - first > 367L * 86400000) throw HostError("invalid_argument", "时间跨度过长")
            }
        }
    }

    fun events(call: MethodCall): List<Map<String, Any?>> {
        val request = EventQuery(call)
        val args = request.ids.map(Long::toString).toMutableList()
        var filter = "${Instances.VISIBLE}=1 AND ${Instances.CALENDAR_ID} IN (${placeholders(args.size)})"
        if (request.allStart != null && request.allEnd != null) {
            val overlap = "${Instances.BEGIN}<? AND (${Instances.END}>? OR ${Instances.BEGIN}>=?)"
            filter += " AND ((${Instances.ALL_DAY}=0 AND $overlap) OR (${Instances.ALL_DAY}=1 AND $overlap))"
            args += listOf(request.end, request.start, request.start, request.allEnd,
                request.allStart, request.allStart).map(Long::toString)
        }
        val columns = mutableListOf(Instances.EVENT_ID, Instances.CALENDAR_ID, Instances.BEGIN, Instances.END)
        columns += request.fields.map { when (it) {
            "title" -> Instances.TITLE
            "location" -> Instances.EVENT_LOCATION
            else -> Instances.ALL_DAY
        } }
        val uri = Instances.CONTENT_URI.buildUpon().apply {
            ContentUris.appendId(this, request.first)
            ContentUris.appendId(this, request.last)
        }.build()
        return query(uri, columns, filter, args, "${Instances.BEGIN},${Instances.EVENT_ID}").use { rows ->
            buildList {
                while (size < request.limit && rows.moveToNext()) add(buildMap {
                    put("eventId", rows.getLong(0))
                    put("calendarId", rows.getLong(1))
                    put("startMs", rows.getLong(2))
                    put("endMs", rows.getLong(3))
                    request.fields.forEachIndexed { index, field ->
                        put(field, if (field == "allDay") rows.getInt(index + 4) != 0 else rows.getString(index + 4))
                    }
                })
            }
        }
    }

    fun contacts(call: MethodCall): List<Map<String, Any?>> {
        val limit = limit(call)
        val search = contactQuery(call)
        val fields = fields(call, "name", "phone")
        val columns = mutableListOf(Contacts._ID)
        if ("name" in fields) columns += Contacts.DISPLAY_NAME_PRIMARY
        val uri = Uri.withAppendedPath(Contacts.CONTENT_FILTER_URI, Uri.encode(search)).buildUpon()
            .appendQueryParameter("limit", limit.toString()).build()
        val names = linkedMapOf<String, String?>()
        query(uri, columns, null, null, Contacts.SORT_KEY_PRIMARY).use { rows ->
            while (names.size < limit && rows.moveToNext())
                names[rows.getString(0)] = if ("name" in fields) rows.getString(1) else null
        }
        val phones = mutableMapOf<String, MutableList<String?>>()
        if (names.isNotEmpty() && "phone" in fields) {
            query(Phone.CONTENT_URI, listOf(Phone.CONTACT_ID, Phone.NUMBER),
                "${Phone.CONTACT_ID} IN (${placeholders(names.size)})", names.keys.toList(),
                "${Phone.IS_SUPER_PRIMARY} DESC").use { rows ->
                while (rows.moveToNext()) {
                    val numbers = phones.getOrPut(rows.getString(0)) { mutableListOf() }
                    if (numbers.size < 32) numbers.add(rows.getString(1))
                }
            }
        }
        return names.map { (id, name) -> buildMap {
            if ("name" in fields) put("name", name)
            if ("phone" in fields) put("phone", phones[id].orEmpty())
        } }
    }

    companion object {
        private fun placeholders(count: Int) = List(count) { "?" }.joinToString(",")

        fun limit(call: MethodCall): Int {
            val value = call.argument<Number>("limit")?.toLong() ?: return 50
            if (value !in 1..100) throw HostError("invalid_argument", "limit 必须在 1 到 100 之间")
            return value.toInt()
        }

        fun contactQuery(call: MethodCall): String {
            val query = requireNotNull(call.argument<String>("query")).trim()
            if (query.length !in 1..128) throw HostError("invalid_argument", "请输入 1 至 128 个字符的联系人名称")
            return query
        }

        fun fields(call: MethodCall, vararg allowed: String): List<String> {
            val fields = call.argument<List<String>>("fields") ?: return listOf(allowed.first())
            if (fields.size > allowed.size || fields.any { it !in allowed })
                throw HostError("invalid_argument", "所请求字段不受支持")
            return fields
        }
    }
}
