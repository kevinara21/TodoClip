package com.example.universalmediainstaller.pdf

import java.io.File

/** A PDF or a photo the user added, copied to the cache so it stays readable. */
class PdfSource(val file: File, val name: String, val isImage: Boolean)

/** One sheet of the document being put together. [rotation] is what the user turned it, clockwise. */
data class PdfPage(val id: Long, val source: PdfSource, val index: Int, val rotation: Int = 0)

/** What can be done with the list of sheets; no Android here, so it can be tested. */
object PdfPages {

    /** "1-3, 8, 12-" as positions from 0. Null when it cannot be understood or nothing is in range. */
    fun parseRange(text: String, count: Int): Set<Int>? {
        val result = sortedSetOf<Int>()
        for (part in text.split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }) {
            val m = Regex("""(\d{1,6})?(-)?(\d{1,6})?""").matchEntire(part) ?: return null
            val (a, dash, z) = m.destructured
            if (a.isEmpty() && z.isEmpty()) return null
            val from = a.toIntOrNull() ?: 1
            val to = if (dash.isEmpty()) from else z.toIntOrNull() ?: count
            for (i in maxOf(1, minOf(from, to))..minOf(count, maxOf(from, to))) result += i - 1
        }
        return result.ifEmpty { null }
    }

    /** Puts the sheets in [ids], in their current order, so that the first one ends up at [position] (from 1). */
    fun moveTo(pages: List<PdfPage>, ids: Set<Long>, position: Int): List<PdfPage> {
        val (moving, rest) = pages.partition { it.id in ids }
        val at = (position - 1).coerceIn(0, rest.size)
        return rest.take(at) + moving + rest.drop(at)
    }

    /** After dragging [dragged] to its place in [order], the other [ids] go with it, as they were sorted in [before]. */
    fun gather(before: List<PdfPage>, order: List<PdfPage>, ids: Set<Long>, dragged: Long): List<PdfPage> =
        moveTo(before, ids, order.takeWhile { it.id != dragged }.count { it.id !in ids } + 1)

    fun rotate(pages: List<PdfPage>, ids: Set<Long>) =
        pages.map { if (it.id in ids) it.copy(rotation = (it.rotation + 90) % 360) else it }

    /** How many colors a JPEG stores (3 is the usual), or 0 if this is not one. */
    fun jpegComponents(bytes: ByteArray): Int {
        fun at(i: Int) = bytes[i].toInt() and 0xFF
        if (bytes.size < 4 || at(0) != 0xFF || at(1) != 0xD8) return 0
        var i = 2
        while (i + 9 < bytes.size) {
            if (at(i) != 0xFF) return 0
            val marker = at(i + 1)
            if (marker == 0xFF) { i++; continue }
            if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) return at(i + 9)
            i += 2 + (at(i + 2) shl 8 or at(i + 3))
        }
        return 0
    }

    /** "Tarea.pdf" → "Tarea"; without what a file name cannot have. */
    fun cleanName(name: String): String =
        name.trim().removeSuffix(".pdf").removeSuffix(".PDF").replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), " ")
            .trim().trimStart('.').take(80).ifBlank { "Documento" }
}
