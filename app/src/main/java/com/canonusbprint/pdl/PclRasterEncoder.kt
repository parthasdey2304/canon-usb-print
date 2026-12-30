package com.canonusbprint.pdl

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import com.canonusbprint.data.DitherMode
import com.canonusbprint.data.OutputLanguage
import com.canonusbprint.data.PaperSize
import com.canonusbprint.data.PrintJobSettings
import com.canonusbprint.data.ResolvedDuplexPlan
import com.canonusbprint.data.ResolvedOrientation
import com.canonusbprint.data.resolveDuplexPlan
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import kotlin.math.roundToInt

/**
 * Memory-safe streaming PDL encoder for Canon imageRUNNER iR3225 / iR3235.
 * Supports:
 *  - PCL 5e Raster + TIFF PackBits (*b2M) compression (default, universally supported)
 *  - PostScript Level 2 DSC (for optional PS kit)
 *  - Raw PDF Direct (for optional Direct Print kit)
 *
 * Strictly enforces PJL duplex binding rules and recycles every Bitmap immediately after encoding.
 */
object PclRasterEncoder {

    const val UEL = "\u001B%-12345X"
    private const val ESC = "\u001B"

    /** Pure-JVM PJL header builder (unit-testable). */
    fun buildPjlHeader(
        plan: ResolvedDuplexPlan,
        copies: Int,
        dpi: Int,
        language: OutputLanguage,
        jobName: String = "CanonUsbPrint",
    ): ByteArray {
        val safeName = jobName.replace("\"", "'").take(40)
        val safeCopies = copies.coerceIn(1, 999)
        val sb = StringBuilder()
        sb.append(UEL)
        sb.append("@PJL JOB NAME=\"").append(safeName).append("\"\r\n")
        sb.append("@PJL SET COPIES=").append(safeCopies).append("\r\n")
        sb.append(plan.pjlDuplexLine).append("\r\n")
        plan.pjlBindingLine?.let { sb.append(it).append("\r\n") }
        sb.append("@PJL SET RESOLUTION=").append(dpi).append("\r\n")
        sb.append("@PJL ENTER LANGUAGE=").append(language.pjlLanguage).append("\r\n")
        return sb.toString().toByteArray(Charsets.US_ASCII)
    }

    /** Pure-JVM PJL job terminator (unit-testable). */
    fun buildPjlFooter(): ByteArray {
        return "$UEL@PJL EOJ\r\n$UEL".toByteArray(Charsets.US_ASCII)
    }

    /**
     * Pure-JVM 1-page diagnostic test sheet (works on Android 4.4 KitKat API 19 through Android 16
     * without PdfRenderer or Bitmap allocation). Verifies real USB OTG transport end-to-end.
     */
    fun buildQuickTestPage(
        plan: ResolvedDuplexPlan,
        paper: PaperSize,
        dpi: Int,
        language: OutputLanguage,
        deviceLabel: String = "Android Device",
    ): ByteArray {
        val out = ByteArrayOutputStream(2048)
        out.write(buildPjlHeader(plan, copies = 1, dpi = dpi, language = language, jobName = "CanonTestPage"))

        val safeDevice = deviceLabel.replace(Regex("[^\\x20-\\x7E]"), "").take(48)
        when (language) {
            OutputLanguage.POSTSCRIPT -> {
                val pw = if (plan.orientation == ResolvedOrientation.LANDSCAPE) paper.heightPts else paper.widthPts
                val ph = if (plan.orientation == ResolvedOrientation.LANDSCAPE) paper.widthPts else paper.heightPts
                val ps = """
                    %!PS-Adobe-3.0
                    << /PageSize [$pw $ph] /Duplex false >> setpagedevice
                    /Helvetica-Bold findfont 22 scalefont setfont
                    54 ${ph - 90} moveto (Canon USB Print v2.0.0 - TEST PAGE) show
                    /Helvetica findfont 13 scalefont setfont
                    54 ${ph - 125} moveto (Standalone USB OTG Direct Print OK!) show
                    54 ${ph - 150} moveto (Device: $safeDevice) show
                    54 ${ph - 175} moveto (Paper: ${paper.label} | DPI: $dpi | Mode: POSTSCRIPT) show
                    2 setlinewidth 40 40 ${pw - 80} ${ph - 80} rectstroke
                    showpage
                    %%EOF
                """.trimIndent() + "\n"
                out.write(ps.toByteArray(Charsets.US_ASCII))
            }

            OutputLanguage.RAW_PDF -> {
                val streamText = "BT /F1 18 Tf 50 760 Td (Canon USB Print v2.0.0 - TEST PAGE) Tj " +
                    "0 -28 Td /F1 12 Tf (Standalone USB OTG Direct Print OK!) Tj " +
                    "0 -20 Td (Device: $safeDevice) Tj ET"
                val obj1 = "1 0 obj<< /Type /Catalog /Pages 2 0 R >>endobj\n"
                val obj2 = "2 0 obj<< /Type /Pages /Kids [3 0 R] /Count 1 >>endobj\n"
                val obj3 = "3 0 obj<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${paper.widthPts} ${paper.heightPts}] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>endobj\n"
                val obj4 = "4 0 obj<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>endobj\n"
                val obj5 = "5 0 obj<< /Length ${streamText.length} >>stream\n$streamText\nendstream\nendobj\n"
                val header = "%PDF-1.4\n"
                out.write((header + obj1 + obj2 + obj3 + obj4 + obj5 + "%%EOF\n").toByteArray(Charsets.US_ASCII))
            }

            OutputLanguage.PCL5E -> {
                val sb = StringBuilder()
                sb.append(ESC).append('E') // Reset printer
                sb.append(ESC).append("&l").append(paper.pclCode).append('A')
                val orientCode = if (plan.orientation == ResolvedOrientation.LANDSCAPE) 1 else 0
                sb.append(ESC).append("&l").append(orientCode).append('O')
                sb.append(ESC).append("&l0S") // Single-sided test sheet
                sb.append(ESC).append("&k2G") // CR->CR, LF->CR+LF so lines align neatly
                // Draw outer border rectangle (HP-style PCL fill rule rules)
                sb.append(ESC).append("*p150x150Y").append(ESC).append("*c1950a12b0P")
                sb.append(ESC).append("*p150x820Y").append(ESC).append("*c1950a12b0P")
                sb.append(ESC).append("*p150x150Y").append(ESC).append("*c12a682b0P")
                sb.append(ESC).append("*p2088x150Y").append(ESC).append("*c12a682b0P")
                // Crisp text lines
                sb.append(ESC).append("(s0p10h18v0s3b3T") // Bold larger font
                sb.append(ESC).append("*p240x280Y")
                sb.append("Canon USB Print v2.0.0 - TEST PAGE\n")
                sb.append(ESC).append("(s0p12h12v0s0b3T") // Regular font
                sb.append(ESC).append("*p240x390Y")
                sb.append("Status: Standalone USB OTG print pipeline is WORKING.\n")
                sb.append(ESC).append("*p240x460Y")
                sb.append("Device: ").append(safeDevice).append('\n')
                sb.append(ESC).append("*p240x530Y")
                sb.append("Paper: ").append(paper.label.replace("×", "x")).append(" | Language: PCL 5e | DPI: ").append(dpi).append('\n')
                sb.append(ESC).append("*p240x600Y")
                sb.append("Duplex auto-binding rule ready: Portrait=LONGEDGE, Landscape=SHORTEDGE.\n")
                sb.append(ESC).append("*p240x670Y")
                sb.append("No Canon Direct Connect app required.\n")
                sb.append('\u000C')
                sb.append(ESC).append('E')
                out.write(sb.toString().toByteArray(Charsets.US_ASCII))
            }
        }

        out.write(buildPjlFooter())
        return out.toByteArray()
    }

    /** Renders a crisp preview thumbnail (highRes=true keeps ARGB_8888 for legible main preview). */
    fun renderPreviewThumbnail(
        pdfFile: File,
        pageIndex: Int,
        maxWidthPx: Int = 320,
        highRes: Boolean = false,
    ): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return null
        return runCatching {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    if (pageIndex !in 0 until renderer.pageCount) return null
                    renderer.openPage(pageIndex).use { page ->
                        val scale = maxWidthPx.toFloat() / page.width.toFloat().coerceAtLeast(1f)
                        val w = (page.width * scale).roundToInt().coerceIn(32, maxWidthPx)
                        val h = (page.height * scale).roundToInt().coerceIn(32, (maxWidthPx * 1.6f).roundToInt())
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        Canvas(bmp).drawColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        if (highRes) {
                            bmp
                        } else {
                            val compact = bmp.copy(Bitmap.Config.RGB_565, false)
                            if (compact != null) {
                                bmp.recycle()
                                compact
                            } else {
                                bmp
                            }
                        }
                    }
                }
            }
        }.getOrNull()
    }

    /**
     * Streams a complete print job directly into [output], encoding one page at a time
     * and recycling every page bitmap immediately.
     */
    suspend fun encodePdfToStream(
        pdfFile: File,
        pageIndices: List<Int>,
        settings: PrintJobSettings,
        jobName: String,
        output: OutputStream,
        onPageEvent: ((jobIdx: Int, pdfPageIdx: Int, isBackSide: Boolean, rotated180: Boolean) -> Unit)? = null,
        onPageProgress: (current: Int, total: Int, status: String) -> Unit,
    ) {
        val ctx = currentCoroutineContext()
        require(pageIndices.isNotEmpty()) { "No pages selected to print." }

        // Android 4.4 KitKat (API 19-20) has no native PdfRenderer: allow raw PDF direct passthrough cleanly.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            if (settings.outputLanguage != OutputLanguage.RAW_PDF) {
                error(
                    "Android 4.4 KitKat (API ${Build.VERSION.SDK_INT}) does not include PdfRenderer for rasterizing " +
                        "PDF pages to ${settings.outputLanguage.label}. Switch Output Language to 'Raw PDF Direct' in " +
                        "Settings, or tap 'Test Page' to verify PCL 5e USB printing."
                )
            }
            val plan = resolveDuplexPlan(
                sideMode = settings.sideMode,
                requestedOrientation = settings.orientation,
                pageWidth = settings.paperSize.widthPts,
                pageHeight = settings.paperSize.heightPts,
                evenPageFlip180 = false,
                customDuplex = settings.customDuplex,
                customFlipDirection = settings.customFlipDirection,
            )
            output.write(
                buildPjlHeader(plan, settings.copies, settings.dpi, OutputLanguage.RAW_PDF, jobName)
            )
            onPageEvent?.invoke(0, pageIndices.first(), false, false)
            onPageProgress(0, 1, "Streaming raw PDF (KitKat mode)...")
            pdfFile.inputStream().use { input ->
                val buf = ByteArray(4 * 1024)
                while (true) {
                    ctx.ensureActive()
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                }
            }
            output.write(buildPjlFooter())
            output.flush()
            onPageProgress(1, 1, "Raw PDF sent.")
            return
        }

        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                // Inspect first selected page to lock orientation & auto-binding strictly for the whole job.
                val (firstW, firstH) = renderer.openPage(pageIndices.first()).use { p ->
                    p.width to p.height
                }
                val plan = resolveDuplexPlan(
                    sideMode = settings.sideMode,
                    requestedOrientation = settings.orientation,
                    pageWidth = firstW,
                    pageHeight = firstH,
                    evenPageFlip180 = settings.evenPageFlip180,
                    customDuplex = settings.customDuplex,
                    customFlipDirection = settings.customFlipDirection,
                )

                // Always emit strict PJL job wrapper
                output.write(
                    buildPjlHeader(
                        plan = plan,
                        copies = settings.copies,
                        dpi = settings.dpi,
                        language = settings.outputLanguage,
                        jobName = jobName,
                    )
                )

                when (settings.outputLanguage) {
                    OutputLanguage.RAW_PDF -> {
                        onPageEvent?.invoke(0, pageIndices.first(), false, false)
                        onPageProgress(0, 1, "Streaming raw PDF to printer...")
                        ctx.ensureActive()
                        pdfFile.inputStream().use { input ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                ctx.ensureActive()
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                            }
                        }
                        onPageProgress(1, 1, "Raw PDF sent.")
                    }

                    OutputLanguage.POSTSCRIPT -> {
                        writePostScriptHeader(output, plan, settings.paperSize, settings.dpi)
                        pageIndices.forEachIndexed { jobIdx, pdfIdx ->
                            ctx.ensureActive()
                            val isBack = plan.binding != null && (jobIdx % 2 == 1)
                            val rotate180 = settings.shouldRotatePage180(pdfIdx, jobIdx, plan)
                            onPageEvent?.invoke(jobIdx, pdfIdx, isBack, rotate180)
                            onPageProgress(
                                jobIdx + 1,
                                pageIndices.size,
                                "Encoding PS page ${jobIdx + 1}/${pageIndices.size}" +
                                    (if (isBack) " [Back]" else " [Front]") +
                                    (if (rotate180) " (180° flip)" else ""),
                            )
                            val bmp = renderPageForPrint(
                                renderer = renderer,
                                pdfPageIndex = pdfIdx,
                                targetOrientation = plan.orientation,
                                paper = settings.paperSize,
                                dpi = settings.dpi,
                                rotate180 = rotate180,
                            )
                            try {
                                val mono = bitmapToMonoBytes(bmp, settings.ditherMode)
                                writePostScriptPage(
                                    output = output,
                                    pageNumber = jobIdx + 1,
                                    width = bmp.width,
                                    height = bmp.height,
                                    monoPacked = mono,
                                    paper = settings.paperSize,
                                    orientation = plan.orientation,
                                )
                            } finally {
                                bmp.recycle()
                            }
                        }
                        output.write("%%Trailer\n%%EOF\n".toByteArray(Charsets.US_ASCII))
                    }

                    OutputLanguage.PCL5E -> {
                        writePclDocumentHeader(output, plan, settings.paperSize, settings.dpi, settings.copies)
                        pageIndices.forEachIndexed { jobIdx, pdfIdx ->
                            ctx.ensureActive()
                            val isBack = plan.binding != null && (jobIdx % 2 == 1)
                            val rotate180 = settings.shouldRotatePage180(pdfIdx, jobIdx, plan)
                            onPageEvent?.invoke(jobIdx, pdfIdx, isBack, rotate180)
                            onPageProgress(
                                jobIdx + 1,
                                pageIndices.size,
                                "Encoding page ${jobIdx + 1}/${pageIndices.size}" +
                                    (if (isBack) " [Back]" else " [Front]") +
                                    (if (rotate180) " (180° flip)" else ""),
                            )
                            val bmp = renderPageForPrint(
                                renderer = renderer,
                                pdfPageIndex = pdfIdx,
                                targetOrientation = plan.orientation,
                                paper = settings.paperSize,
                                dpi = settings.dpi,
                                rotate180 = rotate180,
                            )
                            try {
                                writePclRasterPage(output, bmp, settings.ditherMode)
                            } finally {
                                bmp.recycle()
                            }
                        }
                        // Reset PCL engine cleanly
                        output.write("${ESC}E".toByteArray(Charsets.US_ASCII))
                    }
                }

                output.write(buildPjlFooter())
                output.flush()
            }
        }
    }

    private fun writePclDocumentHeader(
        output: OutputStream,
        plan: ResolvedDuplexPlan,
        paper: PaperSize,
        dpi: Int,
        copies: Int,
    ) {
        val sb = StringBuilder()
        sb.append(ESC).append('E') // Reset printer
        // Paper size (A4 = 26, Letter = 2)
        sb.append(ESC).append("&l").append(paper.pclCode).append('A')
        // Orientation: 0 = Portrait, 1 = Landscape
        val orientCode = if (plan.orientation == ResolvedOrientation.LANDSCAPE) 1 else 0
        sb.append(ESC).append("&l").append(orientCode).append('O')
        // Duplex mode in PCL as reinforcement alongside PJL: 0 = simplex, 1 = long-edge, 2 = short-edge
        val duplexCode = when {
            plan.binding == null -> 0
            plan.binding == com.canonusbprint.data.DuplexBinding.LONG_EDGE -> 1
            else -> 2
        }
        sb.append(ESC).append("&l").append(duplexCode).append('S')
        sb.append(ESC).append("&l").append(copies.coerceIn(1, 999)).append('X')
        // Zero margins for full-bleed raster placement starting at top-left
        sb.append(ESC).append("&l0E")
        sb.append(ESC).append("&a0L")
        // Set raster resolution (e.g. 300 DPI)
        sb.append(ESC).append("*t").append(dpi).append('R')
        output.write(sb.toString().toByteArray(Charsets.US_ASCII))
    }

    private fun writePclRasterPage(
        output: OutputStream,
        bitmap: Bitmap,
        ditherMode: DitherMode,
    ) {
        val width = bitmap.width
        val height = bitmap.height
        val rowBytes = (width + 7) / 8

        // Position cursor at origin and start raster graphics at left margin with PackBits compression (*b2M)
        val start = StringBuilder()
            .append(ESC).append("*p0x0Y")
            .append(ESC).append("*r").append(width).append('S')
            .append(ESC).append("*r1A")
            .append(ESC).append("*b2M")
            .toString()
        output.write(start.toByteArray(Charsets.US_ASCII))

        val lumaRow = IntArray(width)
        val nextErr = if (ditherMode == DitherMode.FLOYD_STEINBERG) IntArray(width + 2) else IntArray(0)
        val curErr = if (ditherMode == DitherMode.FLOYD_STEINBERG) IntArray(width + 2) else IntArray(0)
        val pixels = IntArray(width)
        val packedRow = ByteArray(rowBytes)

        for (y in 0 until height) {
            bitmap.getPixels(pixels, 0, width, 0, y, width, 1)
            for (x in 0 until width) {
                val p = pixels[x]
                // Fast luminance (0..255) treating transparent pixels as white
                val a = (p ushr 24) and 0xFF
                if (a < 16) {
                    lumaRow[x] = 255
                } else {
                    val r = (p ushr 16) and 0xFF
                    val g = (p ushr 8) and 0xFF
                    val b = p and 0xFF
                    lumaRow[x] = (r * 77 + g * 150 + b * 29) shr 8
                }
            }

            if (ditherMode == DitherMode.FLOYD_STEINBERG) {
                encodeRowFloydSteinberg(lumaRow, curErr, nextErr, packedRow)
            } else {
                encodeRowThreshold(lumaRow, packedRow)
            }

            val compressed = encodePackBits(packedRow)
            output.write("${ESC}*b${compressed.size}W".toByteArray(Charsets.US_ASCII))
            output.write(compressed)
        }

        // End raster graphics & eject page (Form Feed)
        output.write("${ESC}*rC\u000C".toByteArray(Charsets.US_ASCII))
    }

    private fun writePostScriptHeader(
        output: OutputStream,
        plan: ResolvedDuplexPlan,
        paper: PaperSize,
        dpi: Int,
    ) {
        val duplexDict = if (plan.binding == null) {
            "<< /Duplex false >> setpagedevice"
        } else {
            val tumble = plan.binding == com.canonusbprint.data.DuplexBinding.SHORT_EDGE
            "<< /Duplex true /Tumble $tumble >> setpagedevice"
        }
        val pw = if (plan.orientation == ResolvedOrientation.LANDSCAPE) paper.heightPts else paper.widthPts
        val ph = if (plan.orientation == ResolvedOrientation.LANDSCAPE) paper.widthPts else paper.heightPts
        val header = """
            %!PS-Adobe-3.0
            %%Creator: CanonUsbPrint Android
            %%LanguageLevel: 2
            %%DocumentData: Clean7Bit
            %%EndComments
            << /PageSize [$pw $ph] >> setpagedevice
            $duplexDict
            % DPI=$dpi
        """.trimIndent() + "\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
    }

    private fun writePostScriptPage(
        output: OutputStream,
        pageNumber: Int,
        width: Int,
        height: Int,
        monoPacked: ByteArray,
        paper: PaperSize,
        orientation: ResolvedOrientation,
    ) {
        val pw = if (orientation == ResolvedOrientation.LANDSCAPE) paper.heightPts else paper.widthPts
        val ph = if (orientation == ResolvedOrientation.LANDSCAPE) paper.widthPts else paper.heightPts
        val header = """
            %%Page: $pageNumber $pageNumber
            gsave
            $pw $ph scale
            $width $height 1 [$width 0 0 -$height 0 $height]
            currentfile /ASCIIHexDecode filter
            image
        """.trimIndent() + "\n"
        output.write(header.toByteArray(Charsets.US_ASCII))

        // PostScript image expects 1=white, 0=black (invert PCL convention)
        val hexChars = "0123456789ABCDEF".toCharArray()
        val lineBuf = ByteArray(81)
        var linePos = 0
        for (byte in monoPacked) {
            val inv = (byte.toInt().inv()) and 0xFF
            lineBuf[linePos++] = hexChars[inv ushr 4].code.toByte()
            lineBuf[linePos++] = hexChars[inv and 0x0F].code.toByte()
            if (linePos >= 80) {
                lineBuf[linePos++] = '\n'.code.toByte()
                output.write(lineBuf, 0, linePos)
                linePos = 0
            }
        }
        if (linePos > 0) {
            lineBuf[linePos++] = '\n'.code.toByte()
            output.write(lineBuf, 0, linePos)
        }
        output.write(">\ngrestore\nshowpage\n".toByteArray(Charsets.US_ASCII))
    }

    /**
     * Renders a single PDF page onto a fresh white ARGB_8888 Bitmap sized for the requested DPI,
     * auto-rotating 90° to match [targetOrientation] and optionally flipping 180° for even pages.
     */
    private fun renderPageForPrint(
        renderer: PdfRenderer,
        pdfPageIndex: Int,
        targetOrientation: ResolvedOrientation,
        paper: PaperSize,
        dpi: Int,
        rotate180: Boolean,
    ): Bitmap {
        renderer.openPage(pdfPageIndex).use { page ->
            val srcIsLandscape = page.width > page.height
            val dstIsLandscape = targetOrientation == ResolvedOrientation.LANDSCAPE

            val targetW = ((if (dstIsLandscape) paper.heightInches else paper.widthInches) * dpi).roundToInt()
            val targetH = ((if (dstIsLandscape) paper.widthInches else paper.heightInches) * dpi).roundToInt()

            // Render directly to printable target dimensions while preserving aspect ratio (letterboxed cleanly on white)
            val canvasBmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(canvasBmp)
            canvas.drawColor(Color.WHITE)

            val needQuarterTurn = srcIsLandscape != dstIsLandscape
            val baseRotation = if (needQuarterTurn) 90f else 0f
            val totalRotation = baseRotation + if (rotate180) 180f else 0f

            val drawW = if (needQuarterTurn) page.height.toFloat() else page.width.toFloat()
            val drawH = if (needQuarterTurn) page.width.toFloat() else page.height.toFloat()
            val scale = minOf(targetW.toFloat() / drawW, targetH.toFloat() / drawH)

            val matrix = Matrix().apply {
                postTranslate(-page.width / 2f, -page.height / 2f)
                postRotate(totalRotation)
                postScale(scale, scale)
                postTranslate(targetW / 2f, targetH / 2f)
            }
            page.render(canvasBmp, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
            return canvasBmp
        }
    }

    private fun bitmapToMonoBytes(bitmap: Bitmap, ditherMode: DitherMode): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val rowBytes = (width + 7) / 8
        val out = ByteArray(rowBytes * height)
        val pixels = IntArray(width)
        val lumaRow = IntArray(width)
        val packedRow = ByteArray(rowBytes)
        val curErr = if (ditherMode == DitherMode.FLOYD_STEINBERG) IntArray(width + 2) else IntArray(0)
        val nextErr = if (ditherMode == DitherMode.FLOYD_STEINBERG) IntArray(width + 2) else IntArray(0)

        for (y in 0 until height) {
            bitmap.getPixels(pixels, 0, width, 0, y, width, 1)
            for (x in 0 until width) {
                val p = pixels[x]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                lumaRow[x] = (r * 77 + g * 150 + b * 29) shr 8
            }
            if (ditherMode == DitherMode.FLOYD_STEINBERG) {
                encodeRowFloydSteinberg(lumaRow, curErr, nextErr, packedRow)
            } else {
                encodeRowThreshold(lumaRow, packedRow)
            }
            System.arraycopy(packedRow, 0, out, y * rowBytes, rowBytes)
        }
        return out
    }

    /** Crisp 1-bit text threshold (PCL convention: bit 1 = black ink, bit 0 = white paper). */
    fun encodeRowThreshold(lumaRow: IntArray, destPacked: ByteArray, threshold: Int = 185) {
        destPacked.fill(0)
        for (x in lumaRow.indices) {
            if (lumaRow[x] < threshold) {
                destPacked[x ushr 3] = (destPacked[x ushr 3].toInt() or (0x80 ushr (x and 7))).toByte()
            }
        }
    }

    /** Rolling-buffer Floyd-Steinberg error-diffusion dithering (zero heap allocation per row). */
    fun encodeRowFloydSteinberg(
        lumaRow: IntArray,
        curErr: IntArray,
        nextErr: IntArray,
        destPacked: ByteArray,
    ) {
        destPacked.fill(0)
        nextErr.fill(0)
        val w = lumaRow.size
        for (x in 0 until w) {
            val oldVal = (lumaRow[x] + curErr[x + 1]).coerceIn(0, 255)
            val newVal = if (oldVal < 128) 0 else 255
            val err = oldVal - newVal
            if (newVal == 0) {
                destPacked[x ushr 3] = (destPacked[x ushr 3].toInt() or (0x80 ushr (x and 7))).toByte()
            }
            curErr[x + 2] += (err * 7) / 16
            nextErr[x] += (err * 3) / 16
            nextErr[x + 1] += (err * 5) / 16
            nextErr[x + 2] += err / 16
        }
        System.arraycopy(nextErr, 0, curErr, 0, curErr.size)
    }

    /**
     * Standard TIFF PackBits compression used by PCL 5e compression method 2 (*b2M).
     * Pure-JVM and unit-testable.
     */
    fun encodePackBits(input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(input.size)
        var i = 0
        val n = input.size
        while (i < n) {
            // Check for run of identical bytes (min length 3 for worthwhile RLE)
            var runLen = 1
            while (i + runLen < n && runLen < 128 && input[i + runLen] == input[i]) {
                runLen++
            }
            if (runLen >= 3) {
                out.write((1 - runLen) and 0xFF) // -(runLen - 1) as signed byte
                out.write(input[i].toInt() and 0xFF)
                i += runLen
            } else {
                val litStart = i
                var litLen = 0
                while (i < n && litLen < 128) {
                    var ahead = 1
                    while (i + ahead < n && ahead < 3 && input[i + ahead] == input[i]) {
                        ahead++
                    }
                    if (ahead >= 3) break
                    i++
                    litLen++
                }
                if (litLen > 0) {
                    out.write(litLen - 1)
                    out.write(input, litStart, litLen)
                }
            }
        }
        return out.toByteArray()
    }
}
