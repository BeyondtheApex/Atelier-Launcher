package dev.flutterlauncher.home

import io.flutter.plugin.common.MethodCall

/** Events are fixed UTC instants. The caller's requested range and fields filter the same data on every read. */
internal class PreviewCalendar(session: String, private val stopSubscription: Runnable) :
    PreviewFixture(session, "calendar", R.string.preview_calendar_source, mapOf(
        FixtureMode.SAMPLE to R.string.preview_calendar_sample,
        FixtureMode.MANY to R.string.preview_calendar_many,
        FixtureMode.EMPTY to R.string.preview_calendar_empty,
        FixtureMode.DENIED to R.string.preview_contacts_denied,
        FixtureMode.MISSING to R.string.preview_contacts_missing,
        FixtureMode.DEVICE to R.string.preview_calendar_device
    )) {
    override fun invalidate() = stopSubscription.run()

    override fun fixture(call: MethodCall): Any {
        val count = when (mode) {
            FixtureMode.MANY -> 200
            FixtureMode.EMPTY -> 0
            else -> 3
        }
        return when (call.method) {
            "calendar.listCalendars" -> if (count == 0) emptyList() else listOf(
                mapOf("id" to 1L, "name" to "Preview calendar", "reference" to "preview-calendar-1"))
            "calendar.readEvents" -> events(PersonalData.EventQuery(call), count)
            else -> throw HostError("unavailable", "日历模拟数据不支持此操作")
        }
    }

    private fun events(request: PersonalData.EventQuery, count: Int): List<Map<String, Any>> {
        if (1L !in request.ids) return emptyList()
        return buildList {
            for (index in 0 until count) {
                val allDay = index % 8 == 0
                val start = 1767225600000L + index * 86400000L + if (allDay) 0 else 9 * 3600000L
                val end = start + if (allDay) 86400000L else 3600000L
                val first = if (allDay) request.allStart ?: request.start else request.start
                val last = if (allDay) request.allEnd ?: request.end else request.end
                if (start >= last || end <= first) continue
                add(buildMap {
                    put("eventId", index + 1L)
                    put("calendarId", 1L)
                    put("startMs", start)
                    put("endMs", end)
                    if ("title" in request.fields) put("title", "Preview event ${index + 1}")
                    if ("location" in request.fields) put("location", "Room ${index + 1}")
                    if ("allDay" in request.fields) put("allDay", allDay)
                })
                if (size == request.limit) break
            }
        }
    }
}
