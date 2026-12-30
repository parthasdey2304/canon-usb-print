package com.canonusbprint

import com.canonusbprint.data.OutputLanguage
import com.canonusbprint.data.PageOrientation
import com.canonusbprint.data.PaperSize
import com.canonusbprint.data.PrintSideMode
import com.canonusbprint.data.resolveDuplexPlan
import com.canonusbprint.pdl.PclRasterEncoder
import com.canonusbprint.usb.UsbEndpointSelector
import com.canonusbprint.usb.UsbEndpointSelector.InterfaceCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbEndpointSelectorTest {

    @Test
    fun prefersBidirectionalPrinterClassOverVendorAndUnidirectional() {
        val candidates = listOf(
            InterfaceCandidate(0, 0, 0, 0xFF, 0xFF, 0x00, 0, 64, null),
            InterfaceCandidate(1, 1, 0, 0x07, 0x01, 0x01, 0, 512, null),
            InterfaceCandidate(2, 2, 0, 0x07, 0x01, 0x02, 0, 512, 1),
        )
        val picked = UsbEndpointSelector.selectBestEndpoint(0x04A9, candidates)
        assertNotNull(picked)
        assertEquals(2, picked!!.candidate.interfaceId)
        assertEquals(1, picked.matchTier)
    }

    @Test
    fun fallsBackToKnownCopierVendorInterfaceWhenPrinterClassAbsent() {
        val candidates = listOf(
            InterfaceCandidate(0, 0, 0, 0xFF, 0x00, 0x00, 0, 512, 1),
            InterfaceCandidate(1, 1, 0, 0x08, 0x06, 0x50, 0, 512, 1), // storage ignored
        )
        val picked = UsbEndpointSelector.selectBestEndpoint(0x04A9, candidates)
        assertNotNull(picked)
        assertEquals(0, picked!!.candidate.interfaceId)
        assertEquals(3, picked.matchTier)
    }

    @Test
    fun rejectsHubsHidAndStorageEvenWithFallback() {
        val candidates = listOf(
            InterfaceCandidate(0, 0, 0, 0x09, 0x00, 0x00, 0, 64, null), // Hub
            InterfaceCandidate(1, 1, 0, 0x03, 0x01, 0x02, 0, 64, null), // HID
            InterfaceCandidate(2, 2, 0, 0x08, 0x06, 0x50, 0, 512, 1),   // Storage
        )
        assertNull(UsbEndpointSelector.selectBestEndpoint(0x1234, candidates, allowGenericBulkFallback = true))
    }

    @Test
    fun genericFallbackSelectsUnknownVendorOnlyWhenExplicitlyAllowed() {
        val candidates = listOf(
            InterfaceCandidate(0, 0, 0, 0xFF, 0x01, 0x01, 0, 512, null),
        )
        assertNull(UsbEndpointSelector.selectBestEndpoint(0xBEEF, candidates, allowGenericBulkFallback = false))
        val manual = UsbEndpointSelector.selectBestEndpoint(0xBEEF, candidates, allowGenericBulkFallback = true)
        assertNotNull(manual)
        assertEquals(4, manual!!.matchTier)
    }

    @Test
    fun adaptiveChunkSizeMatchesAndroidApiLevel() {
        assertEquals(4096, UsbEndpointSelector.computeInitialChunkSize(sdkInt = 19, maxPacketSize = 64))
        assertEquals(4096, UsbEndpointSelector.computeInitialChunkSize(sdkInt = 25, maxPacketSize = 512))
        assertEquals(16384, UsbEndpointSelector.computeInitialChunkSize(sdkInt = 26, maxPacketSize = 512))
        assertEquals(16384, UsbEndpointSelector.computeInitialChunkSize(sdkInt = 35, maxPacketSize = 512))
        assertEquals(8192, UsbEndpointSelector.nextSmallerChunk(16384, 512))
        assertEquals(512, UsbEndpointSelector.nextSmallerChunk(512, 512))
        assertEquals(64, UsbEndpointSelector.nextSmallerChunk(128, 64))
    }

    @Test
    fun parsesIeee1284DeviceIdWithBigEndianLengthPrefix() {
        val body = "MFG:Canon;MDL:iR3225;CMD:PJL,PCL,PS,LIPSLX;CLS:PRINTER;"
        val bodyBytes = body.toByteArray(Charsets.ISO_8859_1)
        val total = bodyBytes.size + 2
        val raw = ByteArray(total)
        raw[0] = ((total shr 8) and 0xFF).toByte()
        raw[1] = (total and 0xFF).toByte()
        System.arraycopy(bodyBytes, 0, raw, 2, bodyBytes.size)

        val parsed = UsbEndpointSelector.parseIeee1284DeviceId(raw)
        assertNotNull(parsed)
        assertEquals("Canon", parsed!!.manufacturer)
        assertEquals("iR3225", parsed.model)
        assertEquals("Canon iR3225", parsed.bestName)
        assertEquals("PJL,PCL,PS,LIPSLX", parsed.commandSet)
        assertEquals("PRINTER", parsed.deviceClass)
    }

    @Test
    fun decodesPrinterPortStatusFlagsAccurately() {
        val ready = UsbEndpointSelector.decodePortStatus(0x18) // selected + no error
        assertFalse(ready.paperEmpty)
        assertTrue(ready.selected)
        assertTrue(ready.noError)
        assertFalse(ready.hasWarning)

        val paperOut = UsbEndpointSelector.decodePortStatus(0x30) // paper empty + selected + error
        assertTrue(paperOut.paperEmpty)
        assertTrue(paperOut.selected)
        assertFalse(paperOut.noError)
        assertTrue(paperOut.hasWarning)
        assertTrue(paperOut.summary.contains("PAPER OUT"))
        assertTrue(paperOut.summary.contains("PRINTER ERROR"))
    }

    @Test
    fun quickTestPageBuildsValidPjlWrappedPayloadForAllLanguages() {
        val plan = resolveDuplexPlan(PrintSideMode.SINGLE_SIDED, PageOrientation.PORTRAIT, 595, 842, false)
        for (lang in OutputLanguage.values()) {
            val bytes = PclRasterEncoder.buildQuickTestPage(plan, PaperSize.A4, 300, lang, "Pixel Test")
            val text = String(bytes, Charsets.US_ASCII)
            assertTrue("Missing PJL start for $lang", text.startsWith(PclRasterEncoder.UEL))
            assertTrue("Missing @PJL ENTER LANGUAGE=${lang.pjlLanguage}", text.contains("@PJL ENTER LANGUAGE=${lang.pjlLanguage}\r\n"))
            assertTrue("Missing EOJ for $lang", text.endsWith("${PclRasterEncoder.UEL}@PJL EOJ\r\n${PclRasterEncoder.UEL}"))
            assertTrue("Missing test banner for $lang", text.contains("TEST PAGE"))
        }
    }
}
