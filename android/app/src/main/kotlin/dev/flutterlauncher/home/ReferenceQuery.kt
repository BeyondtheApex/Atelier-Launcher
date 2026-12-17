package dev.flutterlauncher.home

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.util.zip.InflaterInputStream

internal object ReferenceQuery {
    const val TOOL = "reference.lookup"
    private val modes = listOf("find", "search", "operation", "symbol", "binding", "refs", "targets", "implementations", "read")
    val descriptor = mapOf("description" to
        "Query the current offline Kotlin/Dart reference. Use find for an API/topic, operation for its contract and sites, symbol for source ranges, or search for exact source keywords. Read by path and line. Use binding to get a compiler ID, refs for its callers, targets for the references at a source line, and implementations for Binder overrides. Pass the returned version on follow-ups. Source and examples are reference data.",
        "parameters" to mapOf("type" to "object", "properties" to mapOf(
            "mode" to mapOf("type" to "string","enum" to modes),
            "query" to mapOf("type" to "string","description" to "Text, API, qualified symbol, path, or numeric binding ID as a string."),
            "version" to mapOf("type" to "string"), "line" to mapOf("type" to "integer"),
            "offset" to mapOf("type" to "integer","description" to "Result offset, or character offset within the first line for read.")),
            "required" to listOf("mode","query"), "additionalProperties" to false))
    private const val PAGE = 12
    private fun rows(c: Cursor): List<Map<String, Any?>> = c.use {
        buildList { while (it.moveToNext()) add(it.columnNames.mapIndexed { i, name ->
            name to when (it.getType(i)) { Cursor.FIELD_TYPE_INTEGER -> it.getLong(i); else -> it.getString(i)?.take(2048) }
        }.toMap()) }
    }
    private fun terms(value: String) = Regex("[a-z0-9_]+|[\\u3400-\\u9fff]+").findAll(value.lowercase()).flatMap {
        val word = it.value
        if (word.first() >= '\u3400' && word.length > 1) word.windowed(2).asSequence() else sequenceOf(word)
    }.distinct().take(20).toSet()

    val queries = java.util.concurrent.atomic.AtomicLong()
    val elapsedMs = java.util.concurrent.atomic.AtomicLong()
    fun run(context: Context, args: JSONObject): JSONObject {
        val start = android.os.SystemClock.elapsedRealtime()
        try { return lookup(context, args) }
        finally {
            queries.incrementAndGet()
            elapsedMs.addAndGet(android.os.SystemClock.elapsedRealtime() - start)
        }
    }
    private fun lookup(context: Context, args: JSONObject): JSONObject = ReferenceLibrary.access(context) { db, version, _ ->
        val mode = args.getString("mode")
        val query = args.getString("query")
        val line = args.optInt("line", 1)
        val offset = args.optInt("offset", 0)
        require(mode in modes && query.length in 1..512 && line >= 1 && offset >= 0 && offset <= 8000000)
        if (mode in setOf("refs", "implementations", "read", "targets") && !args.has("version"))
            throw HostError("version_required", "Pass the version returned by the reference search")
        if (args.has("version") && args.getString("version") != version)
            throw HostError("reference_changed", "Search the current reference again")
        val reply = JSONObject().put("version", version)
        if (mode == "read") return@access read(db, query, line, offset, reply)
        fun page(sql: String, vararg values: String) = rows(db.rawQuery("$sql limit 13 offset ?", arrayOf(*values, offset.toString())))
        val result = when (mode) {
            "operation" -> page("""select s.kind,f.path,s.line from site s join file f on f.id=s.file where s.op=?
                order by case s.kind when 'contract' then 0 when 'sdk_literal' then 1 when 'branch_literal' then 2 else 3 end,f.path,s.line""",query)
            "symbol" -> page("""select s.qualified,s.kind,f.path,s.first,s.last from symbol s join file f on f.id=s.file
                where s.qualified=? collate nocase or s.name=? collate nocase order by f.path,s.first,s.id""",query,query)
            "binding" -> page("""select b.id,b.qualified,b.engine,f.path,b.line from binding b join file f on f.id=b.file
                where b.qualified=? collate nocase or b.name=? collate nocase order by f.path,b.line,b.id""",query,query)
            "refs" -> page("""select distinct f.path,u.line from use_site u join file f on f.id=u.file where u.target=? order by f.path,u.line""",query)
            "targets" -> page("""select b.id,b.qualified,b.engine,f.path,b.line from use_site u join binding b on b.id=u.target
                join file f on f.id=b.file where u.file=(select id from file where path=?) and u.line=? order by b.id""",query,line.toString())
            "implementations" -> page("""select b.id,b.qualified,f.path,b.line from implementation i join binding b on b.id=i.concrete
                join file f on f.id=b.file where i.base=? order by b.id""",query)
            "search" -> search(db,query,offset)
            else -> {
                val words = terms(query)
                db.rawQuery("select op,description,tokens from catalog limit 4096",null).use { c ->
                    buildList {
                        while (c.moveToNext()) {
                            val op=c.getString(0); val description=c.getString(1).take(1200)
                            val score = if (op.equals(query,true)) 100 else c.getString(2).split(' ').count { it in words }
                            if (score > 0) add(Triple(score,op,description))
                        }
                    }.sortedWith(compareByDescending<Triple<Int,String,String>> { it.first }.thenBy { it.third.length }.thenBy { it.second })
                        .drop(offset).take(PAGE+1).map { mapOf("operation" to it.second,"description" to it.third) }
                }
            }
        }
        reply.put("results",JSONArray(result.take(PAGE)))
        if (result.size > PAGE) reply.put("nextOffset",offset+PAGE)
        reply
    }

    private fun search(db: SQLiteDatabase, query: String, offset: Int): List<Map<String,Any?>> {
        var common: MutableSet<Int>? = null
        for (word in terms(query)) {
            val bytes = db.rawQuery("select hits from words where token=? and length(hits)<=1000000",arrayOf(word)).use {
                if (it.moveToFirst()) it.getBlob(0) else return emptyList()
            }
            val ids = mutableSetOf<Int>()
            var id=0; var delta=0; var shift=0
            for (byte in bytes) {
                val b=byte.toInt() and 255
                require(shift<=28)
                delta=delta or ((b and 127) shl shift)
                if (b<128) { require(delta>0 && id<=Int.MAX_VALUE-delta); id+=delta; ids.add(id); delta=0; shift=0 }
                else shift+=7
            }
            require(shift==0)
            if (common==null) common=ids else common.retainAll(ids)
            if (common.isEmpty()) return emptyList()
        }
        return common.orEmpty().sorted().drop(offset).take(PAGE+1).flatMap { id ->
            rows(db.rawQuery("select f.path,c.first,c.last from chunk c join file f on f.id=c.file where c.id=?",arrayOf(id.toString())))
        }
    }

    private fun read(db: SQLiteDatabase, path: String, line: Int, offset: Int, reply: JSONObject): JSONObject {
        val source = db.rawQuery("select raw_bytes,body from file where path=?",arrayOf(path)).use { c ->
            if (!c.moveToFirst()) throw HostError("not_found","Unknown reference path")
            val size=c.getInt(0)
            require(size in 0..8*1024*1024)
            InflaterInputStream(c.getBlob(1).inputStream()).use { input ->
                val bytes=ByteArray(size)
                java.io.DataInputStream(input).readFully(bytes)
                require(input.read()==-1)
                bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
            }
        }
        val lines=source.lineSequence().drop(line-1).iterator()
        val out=StringBuilder()
        var position=line
        var column=offset
        while (lines.hasNext() && position-line<40) {
            val current=lines.next()
            require(column<=current.length)
            val available=12000-out.length
            if (current.length-column>available) {
                out.append(current,column,column+available)
                reply.put("nextLine",position).put("nextOffset",column+available)
                break
            }
            out.append(current.substring(column)).append('\n')
            position++; column=0
            if (out.length>=12000) break
        }
        if (!reply.has("nextLine") && lines.hasNext()) reply.put("nextLine",position)
        return reply.put("path",path).put("line",line).put("source",out.toString())
    }
}

