package com.canonusbprint.convert

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Xml
import android.webkit.MimeTypeMap
import com.canonusbprint.data.LoadedDocument
import com.canonusbprint.data.PaperSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile
import kotlin.math.roundToInt

/**
 * 100% offline, zero-bloat document ingestion & conversion pipeline:
 *  - PDF (.pdf): Direct copy into cacheDir.
 *  - DOCX (.docx): Pure OOXML ZipFile + XmlPullParser -> Android PdfDocument Canvas
 *                  (headings, bold/italic, bullets, tables, page breaks, inline images).
 *  - PPTX (.pptx): Pure OOXML ZipFile + XmlPullParser -> Android PdfDocument Canvas
 *                  (one slide per page, preserves exact aspect ratio/landscape, shapes, text, images).
 *  - Legacy DOC/PPT (.doc / .ppt): OLE2 magic detection + readable text extraction fallback
 *                  with clear non-fatal notice recommending .docx/.pptx for best fidelity.
 */
class OfficeToPdfConverter(private val context: Context) {

    suspend fun ingest(
        uri: Uri,
        paperSize: PaperSize = PaperSize.A4,
        onStatus: (String) -> Unit = {},
    ): LoadedDocument = withContext(Dispatchers.IO) {
        val rawName = resolveDisplayName(uri)
        val cacheWorkDir = File(context.cacheDir, "canon_print").apply { mkdirs() }
        val tempInput = File(cacheWorkDir, "input_${System.currentTimeMillis()}.bin")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(tempInput).use { out -> input.copyTo(out) }
        } ?: error("Could not read selected or shared file. Try saving it locally and sharing again.")

        val ext = resolveExtension(rawName, uri, tempInput)
        val displayName = if (rawName.contains('.')) rawName else "$rawName.$ext"
        val inputFile = File(cacheWorkDir, "input_${System.currentTimeMillis()}.$ext")
        if (!tempInput.renameTo(inputFile)) {
            tempInput.copyTo(inputFile, overwrite = true)
            runCatching { tempInput.delete() }
        }

        val notice: String?
        val finalPdf: File

        try {
            when (ext) {
                "pdf" -> {
                    onStatus("Loading PDF...")
                    finalPdf = File(cacheWorkDir, "active_job.pdf")
                    inputFile.copyTo(finalPdf, overwrite = true)
                    notice = null
                }
                "docx" -> {
                    onStatus("Converting Word (.docx) offline to PDF...")
                    finalPdf = File(cacheWorkDir, "active_job.pdf")
                    convertDocxToPdf(inputFile, finalPdf, paperSize)
                    notice = "Converted locally from .docx — verify page breaks & preview before duplex printing."
                }
                "pptx" -> {
                    onStatus("Converting PowerPoint (.pptx) offline to PDF...")
                    finalPdf = File(cacheWorkDir, "active_job.pdf")
                    convertPptxToPdf(inputFile, finalPdf)
                    notice = "Converted locally from .pptx (slide aspect ratio preserved) — preview before printing."
                }
                "doc", "ppt" -> {
                    onStatus("Extracting legacy .$ext text offline to PDF...")
                    finalPdf = File(cacheWorkDir, "active_job.pdf")
                    val extracted = convertLegacyBinaryToPdf(inputFile, finalPdf, paperSize, isSlides = ext == "ppt")
                    notice = if (extracted) {
                        "Legacy .$ext text extracted offline. Complex layouts/images may be simplified — save as .docx/.pptx for best fidelity."
                    } else {
                        "Legacy .$ext had limited readable text. Re-save as .pdf, .docx, or .pptx for accurate layout."
                    }
                }
                else -> error("Unsupported file type '.$ext'. Select PDF, DOC, DOCX, PPT, or PPTX.")
            }
        } finally {
            runCatching { inputFile.delete() }
        }

        val (count, w, h, kitkatFallback) = inspectPdf(finalPdf, paperSize)
        val finalNotice = if (kitkatFallback) {
            listOfNotNull(
                notice,
                "Android 4.4 KitKat lacks native PdfRenderer — PDF streams directly via Raw PDF Direct (@PJL ENTER LANGUAGE=PDF). Quick Test Page still uses PCL 5e."
            ).joinToString(" ")
        } else {
            notice
        }
        LoadedDocument(
            displayName = displayName,
            sourceExtension = ext,
            pdfFile = finalPdf,
            pageCount = count,
            firstPageWidth = w,
            firstPageHeight = h,
            conversionNotice = finalNotice,
            kitkatRawPdfFallback = kitkatFallback,
        )
    }

    private data class PdfMeta(
        val pageCount: Int,
        val width: Int,
        val height: Int,
        val kitkatFallback: Boolean,
    )

    private fun resolveDisplayName(uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            val name = cursor.getString(idx)
                            if (!name.isNullOrBlank()) return name
                        }
                    }
                }
        }
        val segment = uri.lastPathSegment?.substringAfterLast('/')
        return if (!segment.isNullOrBlank()) segment else "shared_document"
    }

    /**
     * Resolves true document extension even when WhatsApp / Google Drive shares a content:// URI
     * with a missing filename extension or generic MIME type (application/octet-stream).
     */
    private fun resolveExtension(displayName: String, uri: Uri, file: File): String {
        val fromName = displayName.substringAfterLast('.', "").lowercase(java.util.Locale.US)
        if (fromName in setOf("pdf", "doc", "docx", "ppt", "pptx")) return fromName

        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()?.lowercase(java.util.Locale.US)
        val fromMime = when (mime) {
            "application/pdf" -> "pdf"
            "application/msword" -> "doc"
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
            "application/vnd.ms-powerpoint" -> "ppt"
            "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx"
            else -> mime?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }?.lowercase(java.util.Locale.US)
        }
        if (fromMime in setOf("pdf", "doc", "docx", "ppt", "pptx")) return fromMime!!

        // Magic-byte inspection fallback
        return runCatching {
            val head = ByteArray(8)
            val n = file.inputStream().use { it.read(head) }
            when {
                n >= 4 && head[0] == '%'.code.toByte() && head[1] == 'P'.code.toByte() &&
                    head[2] == 'D'.code.toByte() && head[3] == 'F'.code.toByte() -> "pdf"
                n >= 2 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() -> {
                    ZipFile(file).use { zip ->
                        when {
                            zip.getEntry("word/document.xml") != null -> "docx"
                            zip.getEntry("ppt/presentation.xml") != null -> "pptx"
                            else -> ""
                        }
                    }
                }
                n >= 4 && (head[0].toInt() and 0xFF) == 0xD0 && (head[1].toInt() and 0xFF) == 0xCF &&
                    (head[2].toInt() and 0xFF) == 0x11 && (head[3].toInt() and 0xFF) == 0xE0 -> "doc"
                else -> fromName
            }
        }.getOrDefault(fromName)
    }

    private fun inspectPdf(file: File, fallbackPaper: PaperSize): PdfMeta {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return PdfMeta(
                pageCount = 1,
                width = fallbackPaper.widthPts,
                height = fallbackPaper.heightPts,
                kitkatFallback = true,
            )
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                require(renderer.pageCount > 0) { "The resulting PDF contains 0 pages." }
                renderer.openPage(0).use { page ->
                    PdfMeta(renderer.pageCount, page.width, page.height, false)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun buildStaticLayoutCompat(
        text: CharSequence,
        paint: TextPaint,
        width: Int,
        alignment: Layout.Alignment = Layout.Alignment.ALIGN_NORMAL,
        spacingMult: Float = 1.15f,
        spacingAdd: Float = 2f,
    ): StaticLayout {
        val safeW = width.coerceAtLeast(1)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            StaticLayout.Builder
                .obtain(text, 0, text.length, paint, safeW)
                .setAlignment(alignment)
                .setLineSpacing(spacingAdd, spacingMult)
                .build()
        } else {
            StaticLayout(text, paint, safeW, alignment, spacingMult, spacingAdd, true)
        }
    }

    // ─────────────────────────── DOCX → PDF ───────────────────────────

    private fun convertDocxToPdf(input: File, output: File, paper: PaperSize) {
        val pageW = paper.widthPts
        val pageH = paper.heightPts
        val margin = 48f
        val contentW = (pageW - margin * 2f).toInt()
        val maxY = pageH - margin

        val pdf = PdfDocument()
        try {
            ZipFile(input).use { zip ->
                val rels = parseRelationships(zip, "word/_rels/document.xml.rels")
                val docEntry = zip.getEntry("word/document.xml")
                    ?: error("Invalid .docx file (missing word/document.xml).")

                val blocks = zip.getInputStream(docEntry).use { parseDocxBlocks(it) }

                var pageNumber = 1
                var page = pdf.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pageNumber).create())
                var canvas = page.canvas
                canvas.drawColor(Color.WHITE)
                var y = margin

                fun nextPage() {
                    pdf.finishPage(page)
                    pageNumber++
                    page = pdf.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pageNumber).create())
                    canvas = page.canvas
                    canvas.drawColor(Color.WHITE)
                    y = margin
                }

                for (block in blocks) {
                    when (block) {
                        is DocBlock.PageBreak -> {
                            if (y > margin + 2f) nextPage()
                        }
                        is DocBlock.Paragraph -> {
                            if (block.text.isBlank() && block.imageRelId == null) {
                                y += 8f
                                if (y > maxY) nextPage()
                                continue
                            }
                            if (block.text.isNotBlank()) {
                                val textSize = when (block.headingLevel) {
                                    1 -> 18f
                                    2 -> 15f
                                    3 -> 13f
                                    else -> block.fontSizePt.coerceIn(8f, 28f)
                                }
                                val style = when {
                                    block.headingLevel > 0 || (block.bold && block.italic) ->
                                        if (block.italic) Typeface.BOLD_ITALIC else Typeface.BOLD
                                    block.bold -> Typeface.BOLD
                                    block.italic -> Typeface.ITALIC
                                    else -> Typeface.NORMAL
                                }
                                val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                                    color = Color.BLACK
                                    this.textSize = textSize
                                    typeface = Typeface.create(Typeface.DEFAULT, style)
                                }
                                val rendered = if (block.isBullet) "•  ${block.text}" else block.text
                                val indent = if (block.isBullet) 14f else 0f
                                val layoutWidth = (contentW - indent).toInt().coerceAtLeast(80)
                                val layout = buildStaticLayoutCompat(
                                    text = rendered,
                                    paint = paint,
                                    width = layoutWidth,
                                    alignment = Layout.Alignment.ALIGN_NORMAL,
                                    spacingMult = 1.15f,
                                    spacingAdd = 2f,
                                )

                                if (y + layout.height > maxY && y > margin + 2f) {
                                    nextPage()
                                }
                                canvas.save()
                                canvas.translate(margin + indent, y)
                                layout.draw(canvas)
                                canvas.restore()
                                y += layout.height + if (block.headingLevel > 0) 8f else 4f
                            }
                            block.imageRelId?.let { rid ->
                                val target = rels[rid]?.let { normalizeZipTarget("word", it) }
                                if (target != null) {
                                    decodeZipBitmap(zip, target, contentW)?.let { bmp ->
                                        try {
                                            val scale = minOf(1f, contentW.toFloat() / bmp.width.toFloat(), (pageH * 0.45f) / bmp.height.toFloat())
                                            val drawW = bmp.width * scale
                                            val drawH = bmp.height * scale
                                            if (y + drawH > maxY && y > margin + 2f) nextPage()
                                            canvas.drawBitmap(bmp, null, RectF(margin, y, margin + drawW, y + drawH), null)
                                            y += drawH + 8f
                                        } finally {
                                            bmp.recycle()
                                        }
                                    }
                                }
                            }
                        }
                        is DocBlock.Table -> {
                            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                color = Color.DKGRAY
                                style = Paint.Style.STROKE
                                strokeWidth = 0.8f
                            }
                            val cellPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                                color = Color.BLACK
                                textSize = 9.5f
                            }
                            for (row in block.rows) {
                                if (row.isEmpty()) continue
                                val colW = contentW.toFloat() / row.size.toFloat()
                                val layouts = row.map { cell ->
                                    buildStaticLayoutCompat(
                                        text = cell,
                                        paint = cellPaint,
                                        width = (colW - 8f).toInt().coerceAtLeast(30),
                                        spacingMult = 1.0f,
                                        spacingAdd = 0f,
                                    )
                                }
                                val rowH = (layouts.maxOfOrNull { it.height } ?: 12) + 8f
                                if (y + rowH > maxY && y > margin + 2f) nextPage()
                                layouts.forEachIndexed { idx, l ->
                                    val x = margin + idx * colW
                                    canvas.drawRect(x, y, x + colW, y + rowH, strokePaint)
                                    canvas.save()
                                    canvas.translate(x + 4f, y + 4f)
                                    l.draw(canvas)
                                    canvas.restore()
                                }
                                y += rowH
                            }
                            y += 8f
                        }
                    }
                }
                pdf.finishPage(page)
            }
            FileOutputStream(output).use { pdf.writeTo(it) }
        } finally {
            pdf.close()
        }
    }

    private sealed class DocBlock {
        data object PageBreak : DocBlock()
        data class Paragraph(
            val text: String,
            val headingLevel: Int = 0,
            val bold: Boolean = false,
            val italic: Boolean = false,
            val fontSizePt: Float = 11f,
            val isBullet: Boolean = false,
            val imageRelId: String? = null,
        ) : DocBlock()

        data class Table(val rows: List<List<String>>) : DocBlock()
    }

    private fun parseDocxBlocks(stream: java.io.InputStream): List<DocBlock> {
        val parser = Xml.newPullParser()
        parser.setInput(stream, "UTF-8")
        val blocks = mutableListOf<DocBlock>()

        var inTable = false
        var inRow = false
        var inCell = false
        val tableRows = mutableListOf<List<String>>()
        val currentRow = mutableListOf<String>()
        val cellText = StringBuilder()

        var inPara = false
        var inRun = false
        var inText = false
        val paraText = StringBuilder()
        var headingLevel = 0
        var bold = false
        var italic = false
        var fontSizePt = 11f
        var isBullet = false
        var imageRelId: String? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            val tag = parser.name
            when (event) {
                XmlPullParser.START_TAG -> when (tag) {
                    "tbl" -> {
                        inTable = true
                        tableRows.clear()
                    }
                    "tr" -> if (inTable) {
                        inRow = true
                        currentRow.clear()
                    }
                    "tc" -> if (inRow) {
                        inCell = true
                        cellText.clear()
                    }
                    "p" -> if (!inCell) {
                        inPara = true
                        paraText.clear()
                        headingLevel = 0
                        bold = false
                        italic = false
                        fontSizePt = 11f
                        isBullet = false
                        imageRelId = null
                    }
                    "pStyle" -> if (inPara) {
                        val v = attrValue(parser, "val").orEmpty()
                        if (v.startsWith("Heading", ignoreCase = true)) {
                            headingLevel = v.filter { it.isDigit() }.toIntOrNull() ?: 1
                        }
                    }
                    "numPr" -> if (inPara) isBullet = true
                    "r" -> inRun = true
                    "b" -> if (inRun && attrValue(parser, "val") != "0") bold = true
                    "i" -> if (inRun && attrValue(parser, "val") != "0") italic = true
                    "sz" -> if (inRun) {
                        attrValue(parser, "val")?.toFloatOrNull()?.let { fontSizePt = it / 2f }
                    }
                    "t" -> inText = true
                    "tab" -> if (inCell) cellText.append("    ") else if (inPara) paraText.append("    ")
                    "br" -> {
                        if (attrValue(parser, "type") == "page" && !inCell) {
                            blocks.add(DocBlock.PageBreak)
                        } else if (inCell) {
                            cellText.append('\n')
                        } else if (inPara) {
                            paraText.append('\n')
                        }
                    }
                    "blip" -> if (inPara) {
                        imageRelId = attrValue(parser, "embed")
                    }
                }
                XmlPullParser.TEXT -> if (inText) {
                    if (inCell) cellText.append(parser.text)
                    else if (inPara) paraText.append(parser.text)
                }
                XmlPullParser.END_TAG -> when (tag) {
                    "t" -> inText = false
                    "r" -> inRun = false
                    "p" -> if (inCell) {
                        if (cellText.isNotEmpty() && !cellText.endsWith("\n")) cellText.append('\n')
                    } else if (inPara) {
                        blocks.add(
                            DocBlock.Paragraph(
                                text = paraText.toString().trimEnd(),
                                headingLevel = headingLevel,
                                bold = bold,
                                italic = italic,
                                fontSizePt = fontSizePt,
                                isBullet = isBullet,
                                imageRelId = imageRelId,
                            )
                        )
                        inPara = false
                    }
                    "tc" -> if (inCell) {
                        currentRow.add(cellText.toString().trim())
                        inCell = false
                    }
                    "tr" -> if (inRow) {
                        tableRows.add(currentRow.toList())
                        inRow = false
                    }
                    "tbl" -> if (inTable) {
                        if (tableRows.isNotEmpty()) blocks.add(DocBlock.Table(tableRows.toList()))
                        inTable = false
                    }
                }
            }
            event = parser.next()
        }
        return blocks
    }

    // ─────────────────────────── PPTX → PDF ───────────────────────────

    private fun convertPptxToPdf(input: File, output: File) {
        val pdf = PdfDocument()
        try {
            ZipFile(input).use { zip ->
                val presEntry = zip.getEntry("ppt/presentation.xml")
                    ?: error("Invalid .pptx file (missing ppt/presentation.xml).")
                val (slideWidthEmu, slideHeightEmu, slideRelIds) = zip.getInputStream(presEntry)
                    .use { parsePptxPresentation(it) }
                val presRels = parseRelationships(zip, "ppt/_rels/presentation.xml.rels")

                // 1 inch = 914400 EMUs = 72 PDF points
                val pageW = ((slideWidthEmu.toFloat() / 914400f) * 72f).roundToInt().coerceIn(360, 1200)
                val pageH = ((slideHeightEmu.toFloat() / 914400f) * 72f).roundToInt().coerceIn(270, 1200)
                val scaleX = pageW.toFloat() / slideWidthEmu.toFloat()
                val scaleY = pageH.toFloat() / slideHeightEmu.toFloat()

                val orderedSlides = slideRelIds
                    .mapNotNull { presRels[it]?.let { tgt -> normalizeZipTarget("ppt", tgt) } }
                    .ifEmpty {
                        zip.entries().toList()
                            .map { it.name }
                            .filter { it.startsWith("ppt/slides/slide") && it.endsWith(".xml") }
                            .sortedBy { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
                    }

                require(orderedSlides.isNotEmpty()) { "No slides found inside .pptx file." }

                orderedSlides.forEachIndexed { idx, slidePath ->
                    val page = pdf.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, idx + 1).create())
                    val canvas = page.canvas
                    canvas.drawColor(Color.WHITE)

                    val entry = zip.getEntry(slidePath)
                    if (entry != null) {
                        val relsPath = slidePath.replace("ppt/slides/", "ppt/slides/_rels/") + ".rels"
                        val slideRels = parseRelationships(zip, relsPath)
                        val elements = zip.getInputStream(entry).use { parseSlideElements(it) }

                        for (el in elements) {
                            when (el) {
                                is SlideElement.Image -> {
                                    val tgt = slideRels[el.relId]?.let { normalizeZipTarget("ppt/slides", it) }
                                    if (tgt != null) {
                                        val dest = RectF(
                                            el.x * scaleX,
                                            el.y * scaleY,
                                            (el.x + el.cx) * scaleX,
                                            (el.y + el.cy) * scaleY,
                                        )
                                        decodeZipBitmap(zip, tgt, dest.width().toInt().coerceAtLeast(64))?.let { bmp ->
                                            try {
                                                canvas.drawBitmap(bmp, null, dest, null)
                                            } finally {
                                                bmp.recycle()
                                            }
                                        }
                                    }
                                }
                                is SlideElement.TextBox -> {
                                    if (el.text.isBlank()) continue
                                    val left = (el.x * scaleX).coerceIn(8f, pageW - 20f)
                                    val top = (el.y * scaleY).coerceIn(8f, pageH - 20f)
                                    val width = (el.cx * scaleX).toInt().coerceIn(80, (pageW - left - 8f).toInt().coerceAtLeast(80))
                                    val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                                        color = el.color ?: Color.BLACK
                                        textSize = (el.fontSizePt * (pageW / 720f)).coerceIn(8f, 44f)
                                        typeface = Typeface.create(Typeface.DEFAULT, if (el.bold) Typeface.BOLD else Typeface.NORMAL)
                                    }
                                    val layout = buildStaticLayoutCompat(
                                        text = el.text,
                                        paint = paint,
                                        width = width,
                                        spacingMult = 1.12f,
                                        spacingAdd = 2f,
                                    )
                                    canvas.save()
                                    canvas.translate(left, top)
                                    layout.draw(canvas)
                                    canvas.restore()
                                }
                            }
                        }
                    }

                    pdf.finishPage(page)
                }
            }
            FileOutputStream(output).use { pdf.writeTo(it) }
        } finally {
            pdf.close()
        }
    }

    private data class PptxMeta(
        val widthEmu: Long,
        val heightEmu: Long,
        val slideRelIds: List<String>,
    )

    private sealed class SlideElement {
        data class TextBox(
            val x: Long,
            val y: Long,
            val cx: Long,
            val cy: Long,
            val text: String,
            val fontSizePt: Float,
            val bold: Boolean,
            val color: Int?,
        ) : SlideElement()

        data class Image(
            val x: Long,
            val y: Long,
            val cx: Long,
            val cy: Long,
            val relId: String,
        ) : SlideElement()
    }

    private fun parsePptxPresentation(stream: java.io.InputStream): PptxMeta {
        val parser = Xml.newPullParser()
        parser.setInput(stream, "UTF-8")
        // Default 16:9 widescreen slide in EMUs
        var cx = 12_192_000L
        var cy = 6_858_000L
        val ids = mutableListOf<String>()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "sldSz" -> {
                        attrValue(parser, "cx")?.toLongOrNull()?.let { cx = it }
                        attrValue(parser, "cy")?.toLongOrNull()?.let { cy = it }
                    }
                    "sldId" -> attrValue(parser, "id")?.let { ids.add(it) }
                }
            }
            event = parser.next()
        }
        return PptxMeta(cx, cy, ids)
    }

    private fun parseSlideElements(stream: java.io.InputStream): List<SlideElement> {
        val parser = Xml.newPullParser()
        parser.setInput(stream, "UTF-8")
        val elements = mutableListOf<SlideElement>()

        var inSp = false
        var inPic = false
        var inText = false
        var x = 457_200L
        var y = 457_200L
        var cx = 8_000_000L
        var cy = 1_200_000L
        val text = StringBuilder()
        var fontSizePt = 18f
        var bold = false
        var color: Int? = null
        var relId: String? = null
        var fallbackY = 350_000L

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            val tag = parser.name
            when (event) {
                XmlPullParser.START_TAG -> when (tag) {
                    "sp" -> {
                        inSp = true
                        x = 457_200L
                        y = fallbackY
                        cx = 9_500_000L
                        cy = 1_500_000L
                        text.clear()
                        fontSizePt = 18f
                        bold = false
                        color = null
                    }
                    "pic" -> {
                        inPic = true
                        x = 457_200L
                        y = fallbackY
                        cx = 4_000_000L
                        cy = 3_000_000L
                        relId = null
                    }
                    "off" -> if (inSp || inPic) {
                        attrValue(parser, "x")?.toLongOrNull()?.let { x = it }
                        attrValue(parser, "y")?.toLongOrNull()?.let { y = it }
                    }
                    "ext" -> if (inSp || inPic) {
                        attrValue(parser, "cx")?.toLongOrNull()?.let { cx = it }
                        attrValue(parser, "cy")?.toLongOrNull()?.let { cy = it }
                    }
                    "rPr" -> if (inSp) {
                        attrValue(parser, "sz")?.toFloatOrNull()?.let { fontSizePt = it / 100f }
                        if (attrValue(parser, "b") == "1") bold = true
                    }
                    "srgbClr" -> if (inSp && color == null) {
                        attrValue(parser, "val")?.let { hex ->
                            runCatching { color = Color.parseColor("#$hex") }
                        }
                    }
                    "t" -> if (inSp) inText = true
                    "blip" -> if (inPic) relId = attrValue(parser, "embed")
                }
                XmlPullParser.TEXT -> if (inText) text.append(parser.text)
                XmlPullParser.END_TAG -> when (tag) {
                    "t" -> inText = false
                    "p" -> if (inSp && text.isNotEmpty() && !text.endsWith("\n")) text.append('\n')
                    "sp" -> {
                        val cleaned = text.toString().trim()
                        if (cleaned.isNotEmpty()) {
                            elements.add(SlideElement.TextBox(x, y, cx, cy, cleaned, fontSizePt, bold, color))
                            fallbackY += 900_000L
                        }
                        inSp = false
                    }
                    "pic" -> {
                        relId?.let { elements.add(SlideElement.Image(x, y, cx, cy, it)) }
                        inPic = false
                    }
                }
            }
            event = parser.next()
        }
        return elements
    }

    // ──────────────────── Legacy binary .DOC / .PPT fallback ────────────────────

    private fun convertLegacyBinaryToPdf(
        input: File,
        output: File,
        paper: PaperSize,
        isSlides: Boolean,
    ): Boolean {
        val bytes = input.readBytes()
        val extracted = extractReadableRuns(bytes)
        val hasText = extracted.isNotEmpty()
        val pageW = if (isSlides) paper.heightPts else paper.widthPts
        val pageH = if (isSlides) paper.widthPts else paper.heightPts
        val margin = 44f
        val contentW = (pageW - margin * 2f).toInt()
        val maxY = pageH - margin

        val pdf = PdfDocument()
        try {
            var pNum = 1
            var page = pdf.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pNum).create())
            var canvas = page.canvas
            canvas.drawColor(Color.WHITE)
            var y = margin

            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = if (isSlides) 13f else 10.5f
            }
            val lines = if (hasText) extracted else listOf(
                "Legacy binary file detected (${input.extension.uppercase()}).",
                "No readable text runs could be extracted safely offline.",
                "For full fidelity, convert or re-save this document as PDF, DOCX, or PPTX.",
            )
            for (line in lines.take(2000)) {
                val layout = buildStaticLayoutCompat(
                    text = line,
                    paint = paint,
                    width = contentW,
                    spacingMult = 1.0f,
                    spacingAdd = 0f,
                )
                if (y + layout.height > maxY && y > margin + 2f) {
                    pdf.finishPage(page)
                    pNum++
                    page = pdf.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pNum).create())
                    canvas = page.canvas
                    canvas.drawColor(Color.WHITE)
                    y = margin
                }
                canvas.save()
                canvas.translate(margin, y)
                layout.draw(canvas)
                canvas.restore()
                y += layout.height + 5f
            }
            pdf.finishPage(page)
            FileOutputStream(output).use { pdf.writeTo(it) }
        } finally {
            pdf.close()
        }
        return hasText
    }

    private fun extractReadableRuns(bytes: ByteArray): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < bytes.size) {
            val b = bytes[i].toInt() and 0xFF
            if (b in 32..126 || b == 9) {
                cur.append(b.toChar())
            } else {
                if (cur.length >= 16) {
                    val s = cur.toString().trim()
                    if (s.count { it.isLetterOrDigit() } >= 8 &&
                        !s.contains("Root Entry") &&
                        !s.contains("SummaryInformation")
                    ) {
                        out.add(s)
                    }
                }
                cur.clear()
            }
            i++
        }
        if (cur.length >= 16) out.add(cur.toString().trim())
        return out.distinct()
    }

    // ─────────────────────────── Zip & XML helpers ───────────────────────────

    private fun parseRelationships(zip: ZipFile, relsPath: String): Map<String, String> {
        val entry = zip.getEntry(relsPath) ?: return emptyMap()
        val map = mutableMapOf<String, String>()
        zip.getInputStream(entry).use { stream ->
            val parser = Xml.newPullParser()
            parser.setInput(stream, "UTF-8")
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name == "Relationship") {
                    val id = attrValue(parser, "Id")
                    val target = attrValue(parser, "Target")
                    if (!id.isNullOrBlank() && !target.isNullOrBlank()) map[id] = target
                }
                event = parser.next()
            }
        }
        return map
    }

    private fun normalizeZipTarget(baseDir: String, rawTarget: String): String {
        val t = rawTarget.trimStart('/')
        if (rawTarget.startsWith("/")) return t
        val parts = (baseDir.split('/') + t.split('/')).toMutableList()
        val out = mutableListOf<String>()
        for (p in parts) {
            when (p) {
                "", "." -> {}
                ".." -> if (out.isNotEmpty()) out.removeAt(out.lastIndex)
                else -> out.add(p)
            }
        }
        return out.joinToString("/")
    }

    private fun decodeZipBitmap(zip: ZipFile, path: String, targetWidth: Int): Bitmap? {
        val entry = zip.getEntry(path) ?: return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            zip.getInputStream(entry).use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= targetWidth.coerceAtLeast(120)) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            zip.getInputStream(entry).use { BitmapFactory.decodeStream(it, null, opts) }
        }.getOrNull()
    }

    private fun attrValue(parser: XmlPullParser, localName: String): String? {
        for (i in 0 until parser.attributeCount) {
            if (parser.getAttributeName(i) == localName) return parser.getAttributeValue(i)
        }
        return null
    }
}
