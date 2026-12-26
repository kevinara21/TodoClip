package com.example.universalmediainstaller

import com.example.universalmediainstaller.pdf.PdfPage
import com.example.universalmediainstaller.pdf.PdfPages
import com.example.universalmediainstaller.pdf.PdfSource
import com.example.universalmediainstaller.pdf.PdfWriter
import com.tom_roush.pdfbox.pdmodel.PDDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PdfTest {
    @get:Rule val tmp = TemporaryFolder()

    private val source = PdfSource(File("x"), "x", false)
    private val pages = List(5) { PdfPage(it + 1L, source, it) }
    private fun ids(p: List<PdfPage>) = p.map { it.id }

    @Test fun ranges() {
        assertEquals(setOf(0, 1, 2, 7), PdfPages.parseRange("1-3, 8", 10))
        assertEquals(setOf(7, 8, 9), PdfPages.parseRange("8-", 10))
        assertEquals(setOf(0, 1), PdfPages.parseRange("-2", 10))
        assertEquals(setOf(1, 2, 3), PdfPages.parseRange("4-2", 10))
        for (bad in listOf("", "hola", "-", "50", "1-2-3")) assertNull(bad, PdfPages.parseRange(bad, 10))
    }

    @Test fun moving() {
        assertEquals(listOf(3L, 1, 2, 4, 5), ids(PdfPages.moveTo(pages, setOf(3), 1)))
        assertEquals(listOf(3L, 4, 5, 1, 2), ids(PdfPages.moveTo(pages, setOf(1, 2), 99)))
        // 1 and 4 are chosen and 4 is dropped after 5: both end there.
        val order = listOf(1L, 2, 3, 5, 4).map { id -> pages.first { it.id == id } }
        assertEquals(listOf(2L, 3, 5, 1, 4), ids(PdfPages.gather(pages, order, setOf(1, 4), 4)))
        assertEquals(listOf(0, 90), PdfPages.rotate(pages.take(2), setOf(2)).map { it.rotation })
        assertEquals("Tarea", PdfPages.cleanName("Tarea.pdf"))
        assertEquals("a b", PdfPages.cleanName("a/b"))
        assertEquals("Documento", PdfPages.cleanName("../"  .replace("..", "")))
    }

    /** Three sheets; the first links to the third, as a table of contents would. */
    private fun sample(name: String, vararg words: String): File {
        val objects = mutableListOf<String>()
        val kids = words.indices.joinToString(" ") { "${4 + it * 2} 0 R" }
        objects += "<</Type/Catalog/Pages 2 0 R>>"
        objects += "<</Type/Pages/Count ${words.size}/Kids[$kids]/MediaBox[0 0 300 400]/Resources<</Font<</F 3 0 R>>>>>>"
        objects += "<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>"
        words.forEachIndexed { i, w ->
            val link = if (i == 0) "/Annots[<</Type/Annot/Subtype/Link/Rect[0 0 9 9]/Dest[${4 + (words.size - 1) * 2} 0 R/Fit]>>]" else ""
            objects += "<</Type/Page/Parent 2 0 R/Contents ${5 + i * 2} 0 R$link>>"
            val text = "BT /F 20 Tf 20 200 Td ($w) Tj ET"
            objects += "<</Length ${text.length}>>stream\n$text\nendstream"
        }
        val out = StringBuilder("%PDF-1.4\n")
        val at = objects.mapIndexed { i, o -> out.length.also { out.append("${i + 1} 0 obj\n$o\nendobj\n") } }
        val xref = out.length
        out.append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        at.forEach { out.append("%010d 00000 n \n".format(it)) }
        out.append("trailer<</Size ${objects.size + 1}/Root 1 0 R>>\nstartxref\n$xref\n%%EOF")
        return tmp.newFile(name).apply { writeText(out.toString()) }
    }

    private fun words(f: File): List<String> = PDDocument.load(f).use { d ->
        d.pages.map { p -> Regex("""\((\w+)\)""").find(p.contents.use { it.readBytes() }.decodeToString())!!.groupValues[1] }
    }

    /** What is in the file, linked or not. */
    private fun everything(f: File): String = PDDocument.load(f).use { d ->
        d.document.objects.mapNotNull { (it.`object` as? com.tom_roush.pdfbox.cos.COSStream)?.createInputStream()?.use { s -> s.readBytes().decodeToString() } }.joinToString("\n")
    }

    private fun write(p: List<PdfPage>) = File(tmp.root, "out${p.hashCode()}.pdf").also { PdfWriter.write(p, it, { _, _ -> error("no photos") }) }

    @Test fun ordersJoinsAndTurns() {
        val a = PdfSource(sample("a.pdf", "UNO", "DOS", "TRES"), "a", false)
        val b = PdfSource(sample("b.pdf", "CUATRO", "CINCO"), "b", false)
        val out = write(listOf(PdfPage(1, b, 1), PdfPage(2, a, 2, 90), PdfPage(3, a, 0)))
        assertEquals(listOf("CINCO", "TRES", "UNO"), words(out))
        PDDocument.load(out).use { d ->
            assertEquals(listOf(0, 90, 0), d.pages.map { it.rotation })
            assertEquals(300f, d.getPage(0).mediaBox.width)
            assertEquals(1, d.getPage(2).annotations.size) // its page is still there, so the link stays
        }
        assertEquals(listOf("UNO", "DOS", "TRES"), words(a.file)) // the original is as it was
    }

    @Test fun removedSheetsAreReallyGone() {
        val a = PdfSource(sample("c.pdf", "UNO", "DOS", "SECRETO"), "c", false)
        val out = write(listOf(PdfPage(1, a, 0), PdfPage(2, a, 1)))
        assertEquals(listOf("UNO", "DOS"), words(out))
        assertTrue(everything(a.file).contains("SECRETO"))
        assertTrue(everything(out).contains("DOS"))
        assertFalse(everything(out).contains("SECRETO"))
    }

    @Test fun jpegs() {
        val rgb = intArrayOf(0xFF, 0xD8, 0xFF, 0xE0, 0, 4, 1, 2, 0xFF, 0xC0, 0, 17, 8, 0, 9, 0, 9, 3, 0, 0, 0)
        assertEquals(3, PdfPages.jpegComponents(rgb.map { it.toByte() }.toByteArray()))
        assertEquals(0, PdfPages.jpegComponents("no es una foto".toByteArray()))
    }
}
