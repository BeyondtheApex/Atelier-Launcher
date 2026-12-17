package dev.flutterlauncher.home

import java.util.ArrayDeque

/** Unified text diff for Android images which ship without the toybox diff applet. */
internal object WorkspaceDiff {
    private const val CONTEXT = 3
    private const val WINDOW = 32

    private class Lines(private val text: String) {
        private var cursor = 0
        val pending = ArrayDeque<String>()

        fun fill(count: Int) {
            while (pending.size < count && cursor < text.length) {
                val newline = text.indexOf('\n', cursor)
                val end = if (newline == -1) text.length else newline + 1
                pending.addLast(text.substring(cursor, end))
                cursor = end
            }
        }
    }

    private fun StringBuilder.line(tag: Char, text: String) {
        append(tag).append(text)
        if (!text.endsWith('\n')) append("\n\\ No newline at end of file\n")
    }

    fun page(name: String, before: String, after: String, offset: Int, limit: Int): Pair<String, Int?> {
        if (before == after) return "" to null
        // Keep only the requested page, plus one code point to determine the next offset.
        val page = StringBuilder()
        var produced = 0L
        fun emit(value: CharSequence) {
            val start = (offset - produced).coerceIn(0, value.length.toLong()).toInt()
            val count = minOf(limit + 2 - page.length, value.length - start)
            page.append(value, start, start + count)
            produced += value.length
        }
        emit("--- a/$name\n+++ b/$name\n")
        val left = Lines(before)
        val right = Lines(after)
        val context = ArrayDeque<String>()
        val body = StringBuilder()
        var oldLine = 0
        var newLine = 0
        var oldStart = 0
        var newStart = 0
        fun flush() {
            if (body.isEmpty()) return
            val trailing = minOf(CONTEXT, context.size)
            context.take(trailing).forEach { body.line(' ', it) }
            val oldCount = oldLine - oldStart - context.size + trailing
            val newCount = newLine - newStart - context.size + trailing
            fun range(start: Int, size: Int) = if (size == 0) "$start,0" else "${start + 1},$size"
            emit("@@ -${range(oldStart, oldCount)} +${range(newStart, newCount)} @@\n")
            emit(body)
            body.setLength(0)
        }

        while (page.length <= limit + 1) {
            left.fill(1)
            right.fill(1)
            if (left.pending.isEmpty() && right.pending.isEmpty()) break
            if (left.pending.isNotEmpty() && left.pending.peekFirst() == right.pending.peekFirst()) {
                context.addLast(left.pending.removeFirst())
                right.pending.removeFirst()
                oldLine++
                newLine++
                if (context.size > CONTEXT * 2) flush()
                if (body.isEmpty()) while (context.size > CONTEXT) context.removeFirst()
                continue
            }
            if (body.isEmpty()) {
                oldStart = oldLine - context.size
                newStart = newLine - context.size
            }
            while (context.isNotEmpty()) body.line(' ', context.removeFirst())
            left.fill(WINDOW)
            right.fill(WINDOW)
            // Synchronize at the nearest equal line. Bound the search even for unrelated files.
            val rightPositions = HashMap<String, Int>()
            right.pending.forEachIndexed { index, line -> rightPositions.putIfAbsent(line, index) }
            var deletes = left.pending.size
            var inserts = right.pending.size
            var best = Int.MAX_VALUE
            left.pending.forEachIndexed { index, line ->
                val other = rightPositions[line]
                if (other != null && index + other < best) {
                    deletes = index
                    inserts = other
                    best = index + other
                }
            }
            repeat(deletes) { body.line('-', left.pending.removeFirst()) }
            repeat(inserts) { body.line('+', right.pending.removeFirst()) }
            oldLine += deletes
            newLine += inserts
        }
        flush()
        var size = minOf(limit, page.length)
        if (size < page.length && page[size - 1].isHighSurrogate()) size += if (size == 1) 1 else -1
        return page.substring(0, size) to if (page.length > size) offset + size else null
    }
}
