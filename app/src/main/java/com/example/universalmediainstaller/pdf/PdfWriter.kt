package com.example.universalmediainstaller.pdf

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import java.io.File

/** Writes a new PDF with sheets of others. They are copied as they are: text stays text and nothing loses quality. */
object PdfWriter {
    private fun memory() = MemoryUsageSetting.setupMixed(32L * 1024 * 1024)

    fun write(
        pages: List<PdfPage>, output: File,
        addImage: (PDDocument, PdfPage) -> Unit,
        onPage: (Int) -> Unit = {}
    ) {
        val open = HashMap<PdfSource, PDDocument>()
        try {
            PDDocument(memory()).use { out ->
                val copies = LinkedHashMap<COSDictionary, PDPage>()
                pages.forEachIndexed { i, page ->
                    onPage(i)
                    if (page.source.isImage) return@forEachIndexed addImage(out, page)
                    val doc = open.getOrPut(page.source) { PDDocument.load(page.source.file, memory()) }
                    val original = doc.getPage(page.index)
                    val copy = out.importPage(original)
                    copy.rotation = Math.floorMod(original.rotation + page.rotation, 360)
                    copies[original.cosObject] = copy
                }
                copies.values.forEach { detach(it, copies) }
                out.save(output)
            }
        } finally {
            open.values.forEach { runCatching { it.close() } }
        }
    }

    /** Saves [file] without its password. Throws InvalidPasswordException when [password] is not the right one. */
    fun unlock(file: File, password: String, output: File) = PDDocument.load(file, password, memory()).use {
        it.isAllSecurityToBeRemoved = true
        it.save(output)
    }

    /**
     * A page can point to others (a table of contents, a form), and whatever it points to is written
     * too. Without this, a sheet the user removed would still be hidden inside the new file.
     */
    private fun detach(page: PDPage, copies: Map<COSDictionary, PDPage>) {
        val dict = page.cosObject
        listOf("B", "AA", "StructParents").forEach { dict.removeItem(COSName.getPDFName(it)) }
        val notes = dict.getDictionaryObject(COSName.ANNOTS) as? COSArray ?: return
        val kept = COSArray()
        for (i in 0 until notes.size()) {
            val note = notes.getObject(i) as? COSDictionary ?: continue
            val action = note.getDictionaryObject(COSName.A) as? COSDictionary
            if (!retarget(note.getDictionaryObject(COSName.DEST), copies)) continue
            if (action != null) {
                if (!retarget(action.getDictionaryObject(COSName.D), copies)) continue
                action.removeItem(COSName.getPDFName("Next"))
                action.removeItem(COSName.getPDFName("SD"))
            }
            listOf("AA", "StructParent").forEach { note.removeItem(COSName.getPDFName(it)) }
            // The parent of a form box lists the boxes of every page.
            if (note.getCOSName(COSName.SUBTYPE) == COSName.WIDGET) note.removeItem(COSName.PARENT)
            note.setItem(COSName.P, dict)
            kept.add(note)
        }
        dict.setItem(COSName.ANNOTS, kept)
    }

    /** Points a link to the copy of its page. False when that page is not in the new file. */
    private fun retarget(target: COSBase?, copies: Map<COSDictionary, PDPage>): Boolean {
        val array = target as? COSArray ?: return true
        val old = (if (array.size() > 0) array.getObject(0) else null) as? COSDictionary ?: return true
        if (copies.values.any { it.cosObject === old }) return true
        val copy = copies[old] ?: return false
        array.set(0, copy.cosObject)
        return true
    }
}
