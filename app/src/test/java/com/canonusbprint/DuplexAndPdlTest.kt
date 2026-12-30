package com.canonusbprint

import com.canonusbprint.data.DuplexBinding
import com.canonusbprint.data.FlipDirection
import com.canonusbprint.data.OutputLanguage
import com.canonusbprint.data.PageOrientation
import com.canonusbprint.data.PrintJobSettings
import com.canonusbprint.data.PrintSideMode
import com.canonusbprint.data.ResolvedOrientation
import com.canonusbprint.data.buildSheetList
import com.canonusbprint.data.resolveDuplexPlan
import com.canonusbprint.pdl.PageRangeParser
import com.canonusbprint.pdl.PclRasterEncoder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class DuplexAndPdlTest {

    @Test
    fun autoLandscapeDuplexUsesShortEdge() {
        val plan = resolveDuplexPlan(
            sideMode = PrintSideMode.DOUBLE_SIDED,
            requestedOrientation = PageOrientation.AUTO,
            pageWidth = 792,
            pageHeight = 612,
            evenPageFlip180 = false,
        )
        assertEquals(ResolvedOrientation.LANDSCAPE, plan.orientation)
        assertEquals(DuplexBinding.SHORT_EDGE, plan.binding)
        assertEquals("@PJL SET DUPLEX=ON", plan.pjlDuplexLine)
        assertEquals("@PJL SET BINDING=SHORTEDGE", plan.pjlBindingLine)
    }

    @Test
    fun autoPortraitDuplexUsesLongEdge() {
        val plan = resolveDuplexPlan(
            sideMode = PrintSideMode.DOUBLE_SIDED,
            requestedOrientation = PageOrientation.AUTO,
            pageWidth = 595,
            pageHeight = 842,
            evenPageFlip180 = false,
        )
        assertEquals(ResolvedOrientation.PORTRAIT, plan.orientation)
        assertEquals(DuplexBinding.LONG_EDGE, plan.binding)
        assertEquals("@PJL SET BINDING=LONGEDGE", plan.pjlBindingLine)
    }

    @Test
    fun squarePageDefaultsToPortraitLongEdge() {
        val plan = resolveDuplexPlan(
            sideMode = PrintSideMode.DOUBLE_SIDED,
            requestedOrientation = PageOrientation.AUTO,
            pageWidth = 600,
            pageHeight = 600,
            evenPageFlip180 = false,
        )
        assertEquals(ResolvedOrientation.PORTRAIT, plan.orientation)
        assertEquals(DuplexBinding.LONG_EDGE, plan.binding)
    }

    @Test
    fun singleSidedDisablesDuplexAndFailsafe() {
        val plan = resolveDuplexPlan(
            sideMode = PrintSideMode.SINGLE_SIDED,
            requestedOrientation = PageOrientation.LANDSCAPE,
            pageWidth = 595,
            pageHeight = 842,
            evenPageFlip180 = true,
        )
        assertEquals("@PJL SET DUPLEX=OFF", plan.pjlDuplexLine)
        assertNull(plan.pjlBindingLine)
        assertFalse(plan.evenPageRotate180)
    }

    @Test
    fun manualLandscapeOverridesPortraitSourceAndSetsShortEdge() {
        val plan = resolveDuplexPlan(
            sideMode = PrintSideMode.DOUBLE_SIDED,
            requestedOrientation = PageOrientation.LANDSCAPE,
            pageWidth = 595,
            pageHeight = 842,
            evenPageFlip180 = true,
        )
        assertEquals(ResolvedOrientation.LANDSCAPE, plan.orientation)
        assertEquals(DuplexBinding.SHORT_EDGE, plan.binding)
        assertTrue(plan.evenPageRotate180)
    }

    @Test
    fun pjlHeaderAndFooterAreStrictForCanon() {
        val plan = resolveDuplexPlan(
            sideMode = PrintSideMode.DOUBLE_SIDED,
            requestedOrientation = PageOrientation.LANDSCAPE,
            pageWidth = 960,
            pageHeight = 540,
            evenPageFlip180 = false,
        )
        val header = String(
            PclRasterEncoder.buildPjlHeader(plan, copies = 2, dpi = 300, language = OutputLanguage.PCL5E, jobName = "Notes.pptx"),
            Charsets.US_ASCII,
        )
        assertTrue(header.startsWith("${PclRasterEncoder.UEL}@PJL JOB NAME=\"Notes.pptx\"\r\n"))
        assertTrue(header.contains("@PJL SET COPIES=2\r\n"))
        assertTrue(header.contains("@PJL SET DUPLEX=ON\r\n"))
        assertTrue(header.contains("@PJL SET BINDING=SHORTEDGE\r\n"))
        assertTrue(header.contains("@PJL SET RESOLUTION=300\r\n"))
        assertTrue(header.endsWith("@PJL ENTER LANGUAGE=PCL\r\n"))

        val footer = String(PclRasterEncoder.buildPjlFooter(), Charsets.US_ASCII)
        assertEquals("${PclRasterEncoder.UEL}@PJL EOJ\r\n${PclRasterEncoder.UEL}", footer)
    }

    @Test
    fun pageRangeParserHandlesRangesAndErrors() {
        assertEquals(listOf(0, 1, 2, 3, 4), PageRangeParser.parse("", 5).getOrThrow())
        assertEquals(listOf(0, 1, 2, 4), PageRangeParser.parse("1-3, 5", 6).getOrThrow())
        assertTrue(PageRangeParser.parse("5-2", 6).isFailure)
        assertTrue(PageRangeParser.parse("1, 9", 6).isFailure)
    }

    @Test
    fun packBitsCompressesAndDecodesCleanly() {
        val sample = byteArrayOf(0, 0, 0, 0, 0, 1, 2, 3, 4, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val compressed = PclRasterEncoder.encodePackBits(sample)
        val decoded = decodePackBits(compressed)
        assertArrayEquals(sample, decoded)
        assertTrue("Expected compression smaller than raw", compressed.size < sample.size)
    }

    @Test
    fun thresholdPacksBlackBitsMsbFirst() {
        val luma = intArrayOf(0, 255, 0, 255, 0, 255, 0, 255)
        val packed = ByteArray(1)
        PclRasterEncoder.encodeRowThreshold(luma, packed, threshold = 185)
        assertEquals(0b10101010.toByte(), packed[0])
    }

    @Test
    fun floydSteinbergHandlesMidGrayWithoutCrash() {
        val luma = IntArray(16) { 128 }
        val curErr = IntArray(18)
        val nextErr = IntArray(18)
        val packed = ByteArray(2)
        PclRasterEncoder.encodeRowFloydSteinberg(luma, curErr, nextErr, packed)
        // Mid-gray should produce mixed black/white dots rather than solid black or solid white
        val bitsOn = packed.sumOf { Integer.bitCount(it.toInt() and 0xFF) }
        assertTrue("Expected dithered pattern, got $bitsOn/16 black bits", bitsOn in 4..12)
    }

    @Test
    fun customModeHorizontalAndVerticalBindingsMatchPhysicalFlip() {
        val portHoriz = resolveDuplexPlan(
            sideMode = PrintSideMode.CUSTOM,
            requestedOrientation = PageOrientation.PORTRAIT,
            pageWidth = 595,
            pageHeight = 842,
            evenPageFlip180 = false,
            customDuplex = true,
            customFlipDirection = FlipDirection.HORIZONTAL,
        )
        assertEquals(DuplexBinding.LONG_EDGE, portHoriz.binding)

        val portVert = resolveDuplexPlan(
            sideMode = PrintSideMode.CUSTOM,
            requestedOrientation = PageOrientation.PORTRAIT,
            pageWidth = 595,
            pageHeight = 842,
            evenPageFlip180 = false,
            customDuplex = true,
            customFlipDirection = FlipDirection.VERTICAL,
        )
        assertEquals(DuplexBinding.SHORT_EDGE, portVert.binding)

        val landHoriz = resolveDuplexPlan(
            sideMode = PrintSideMode.CUSTOM,
            requestedOrientation = PageOrientation.LANDSCAPE,
            pageWidth = 792,
            pageHeight = 612,
            evenPageFlip180 = false,
            customDuplex = true,
            customFlipDirection = FlipDirection.HORIZONTAL,
        )
        assertEquals(DuplexBinding.SHORT_EDGE, landHoriz.binding)

        val landVert = resolveDuplexPlan(
            sideMode = PrintSideMode.CUSTOM,
            requestedOrientation = PageOrientation.LANDSCAPE,
            pageWidth = 792,
            pageHeight = 612,
            evenPageFlip180 = false,
            customDuplex = true,
            customFlipDirection = FlipDirection.VERTICAL,
        )
        assertEquals(DuplexBinding.LONG_EDGE, landVert.binding)
    }

    @Test
    fun customSingleSheetsDisableDuplex() {
        val plan = resolveDuplexPlan(
            sideMode = PrintSideMode.CUSTOM,
            requestedOrientation = PageOrientation.AUTO,
            pageWidth = 595,
            pageHeight = 842,
            evenPageFlip180 = true,
            customDuplex = false,
            customFlipDirection = FlipDirection.VERTICAL,
        )
        assertNull(plan.binding)
        assertEquals("@PJL SET DUPLEX=OFF", plan.pjlDuplexLine)
        assertFalse(plan.evenPageRotate180)
    }

    @Test
    fun buildSheetListPairsDuplexAndSeparatesSingle() {
        val duplex = buildSheetList(totalPages = 5, duplex = true)
        assertEquals(3, duplex.size)
        assertEquals(0, duplex[0].frontPageIndex)
        assertEquals(1, duplex[0].backPageIndex)
        assertEquals(4, duplex[2].frontPageIndex)
        assertNull(duplex[2].backPageIndex)

        val single = buildSheetList(totalPages = 5, duplex = false)
        assertEquals(5, single.size)
        assertTrue(single.all { !it.isDuplex && it.backPageIndex == null })
    }

    @Test
    fun shouldRotatePage180HonorsPerPageCustomAndGlobalFailsafe() {
        val plan = resolveDuplexPlan(
            sideMode = PrintSideMode.CUSTOM,
            requestedOrientation = PageOrientation.PORTRAIT,
            pageWidth = 595,
            pageHeight = 842,
            evenPageFlip180 = true,
            customDuplex = true,
            customFlipDirection = FlipDirection.HORIZONTAL,
        )
        val s = PrintJobSettings(
            sideMode = PrintSideMode.CUSTOM,
            evenPageFlip180 = true,
            customDuplex = true,
            customRotatedPages180 = setOf(0, 1),
        )
        assertTrue("Front P1 manually flipped should rotate", s.shouldRotatePage180(0, 0, plan))
        assertFalse("Back P2 global+custom XOR should cancel back to 0°", s.shouldRotatePage180(1, 1, plan))
        assertFalse("Front P3 untouched should stay 0°", s.shouldRotatePage180(2, 2, plan))
        assertTrue("Back P4 gets global even-page flip", s.shouldRotatePage180(3, 3, plan))
    }

    private fun decodePackBits(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < data.size) {
            val n = data[i++].toInt()
            if (n in 0..127) {
                val count = n + 1
                out.write(data, i, count)
                i += count
            } else if (n in -127..-1) {
                val count = 1 - n
                val b = data[i++].toInt() and 0xFF
                repeat(count) { out.write(b) }
            }
        }
        return out.toByteArray()
    }
}
