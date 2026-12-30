package com.canonusbprint.usb

import com.canonusbprint.data.Ieee1284Info
import com.canonusbprint.data.PrinterPortStatus
import java.util.Locale

/**
 * Pure-JVM universal USB printer interface selector, chunk sizer, and IEEE 1284 parser.
 * Designed so standalone printing works across Canon, Xerox, and generic MFPs on old
 * (Android 4.4 KitKat usbfs) and modern Android ROMs without needing vendor companion apps.
 */
object UsbEndpointSelector {

    const val USB_CLASS_PRINTER = 0x07
    const val USB_CLASS_VENDOR_SPEC = 0xFF
    const val USB_CLASS_PER_INTERFACE = 0x00

    /** Classes that are definitively not raw print queues (prevents grabbing flash drives/mice/hubs). */
    private val NON_PRINTER_CLASSES = setOf(
        0x01, // Audio
        0x02, // CDC Control
        0x03, // HID (keyboard/mouse)
        0x06, // Imaging (MTP/PTP/camera)
        0x08, // Mass storage
        0x09, // USB Hub
        0x0A, // CDC Data
        0x0B, // Smart card
        0x0D, // Content security
        0x0E, // Video
        0x0F, // Personal healthcare
        0x10, // Audio/Video
        0xE0, // Wireless controller (BT/Wi-Fi)
    )

    val KNOWN_PRINTER_VENDORS: Map<Int, String> = mapOf(
        0x04A9 to "Canon",
        0x0924 to "Xerox",
        0x0550 to "Fuji Xerox",
        0x03F0 to "HP",
        0x04F9 to "Brother",
        0x04B8 to "Epson",
        0x05CA to "Ricoh",
        0x0482 to "Kyocera",
        0x132B to "Konica Minolta",
        0x04DD to "Sharp",
        0x04E8 to "Samsung",
        0x043D to "Lexmark",
        0x06BC to "OKI",
        0x232B to "Pantum",
        0x413C to "Dell",
    )

    data class InterfaceCandidate(
        val interfaceIndex: Int,
        val interfaceId: Int,
        val alternateSetting: Int,
        val interfaceClass: Int,
        val interfaceSubclass: Int,
        val interfaceProtocol: Int,
        val bulkOutEndpointIndex: Int,
        val bulkOutMaxPacketSize: Int,
        val bulkInEndpointIndex: Int? = null,
    )

    data class SelectedEndpoint(
        val candidate: InterfaceCandidate,
        val matchTier: Int,
        val tierLabel: String,
        val score: Int,
    )

    fun vendorName(vendorId: Int): String? = KNOWN_PRINTER_VENDORS[vendorId]

    fun isKnownPrinterVendor(vendorId: Int): Boolean = KNOWN_PRINTER_VENDORS.containsKey(vendorId)

    /**
     * 4-tier universal USB interface selection:
     *  - Tier 1: Printer Class (0x07), Bidirectional protocol (2) — optimal for Canon iR3225/iR3235
     *  - Tier 2: Printer Class (0x07), Unidirectional (1) or IEEE 1284.4 (3)
     *  - Tier 3: Printer Class (0x07), other protocol; OR known copier vendor with 0xFF/0x00 BULK OUT
     *  - Tier 4: Fallback generic non-excluded BULK OUT (used for manual device selection / odd firmware)
     */
    fun selectBestEndpoint(
        vendorId: Int,
        candidates: List<InterfaceCandidate>,
        allowGenericBulkFallback: Boolean = false,
    ): SelectedEndpoint? {
        val knownVendor = isKnownPrinterVendor(vendorId)
        var best: SelectedEndpoint? = null

        for (c in candidates) {
            val evaluated = evaluateCandidate(c, knownVendor, allowGenericBulkFallback) ?: continue
            if (best == null || evaluated.score > best.score) {
                best = evaluated
            }
        }
        return best
    }

    private fun evaluateCandidate(
        c: InterfaceCandidate,
        knownVendor: Boolean,
        allowGenericBulkFallback: Boolean,
    ): SelectedEndpoint? {
        if (c.interfaceClass in NON_PRINTER_CLASSES) return null

        val packetBonus = if (c.bulkOutMaxPacketSize >= 512) 4 else if (c.bulkOutMaxPacketSize >= 64) 2 else 0
        val inBonus = if (c.bulkInEndpointIndex != null) 1 else 0
        val tieBreak = packetBonus + inBonus

        return when {
            c.interfaceClass == USB_CLASS_PRINTER && c.interfaceProtocol == 2 ->
                SelectedEndpoint(c, 1, "USB Printer Bidir (0x07/P2)", 1000 + tieBreak)

            c.interfaceClass == USB_CLASS_PRINTER && (c.interfaceProtocol == 1 || c.interfaceProtocol == 3) ->
                SelectedEndpoint(c, 2, "USB Printer (0x07/P${c.interfaceProtocol})", 900 + tieBreak)

            c.interfaceClass == USB_CLASS_PRINTER ->
                SelectedEndpoint(c, 3, "USB Printer Generic (0x07/P${c.interfaceProtocol})", 800 + tieBreak)

            knownVendor && (c.interfaceClass == USB_CLASS_VENDOR_SPEC || c.interfaceClass == USB_CLASS_PER_INTERFACE) ->
                SelectedEndpoint(
                    c,
                    3,
                    String.format(Locale.US, "Vendor Copier BULK OUT (0x%02X)", c.interfaceClass),
                    600 + tieBreak,
                )

            allowGenericBulkFallback ->
                SelectedEndpoint(
                    c,
                    4,
                    String.format(Locale.US, "Fallback BULK OUT (0x%02X)", c.interfaceClass),
                    200 + tieBreak,
                )

            else -> null
        }
    }

    /**
     * Picks an initial bulk transfer chunk size suited for the device's Android usbfs driver:
     *  - API 26+ (Android 8.0+): 16 KB (fast, reliable on modern kernels)
     *  - API 19..25 (KitKat - Nougat): 4 KB (avoids EINVAL/ENOMEM on older EHCI/usbfs drivers)
     */
    fun computeInitialChunkSize(sdkInt: Int, maxPacketSize: Int): Int {
        val safeMaxPkt = maxPacketSize.coerceAtLeast(64)
        val base = if (sdkInt >= 26) 16 * 1024 else 4 * 1024
        if (base < safeMaxPkt) return safeMaxPkt
        val aligned = (base / safeMaxPkt) * safeMaxPkt
        return aligned.coerceAtLeast(safeMaxPkt)
    }

    /** Halves the transfer chunk size on retry, aligned to [maxPacketSize] down to one packet. */
    fun nextSmallerChunk(currentChunk: Int, maxPacketSize: Int): Int {
        val floor = maxPacketSize.coerceAtLeast(64)
        if (currentChunk <= floor) return floor
        val halved = currentChunk / 2
        if (halved <= floor) return floor
        return ((halved / floor) * floor).coerceAtLeast(floor)
    }

    /**
     * Parses an IEEE 1284 Device ID buffer returned by USB Printer Class GET_DEVICE_ID (0xA1, 0x00).
     * First 2 bytes are a big-endian total length prefix per spec.
     */
    fun parseIeee1284DeviceId(raw: ByteArray, length: Int = raw.size): Ieee1284Info? {
        val safeLen = length.coerceIn(0, raw.size)
        if (safeLen == 0) return null

        val startOffset = if (safeLen >= 2) {
            val declared = ((raw[0].toInt() and 0xFF) shl 8) or (raw[1].toInt() and 0xFF)
            if (declared in 2..safeLen) 2 else 0
        } else {
            0
        }

        val endOffset = if (startOffset == 2) {
            val declared = ((raw[0].toInt() and 0xFF) shl 8) or (raw[1].toInt() and 0xFF)
            minOf(safeLen, declared)
        } else {
            safeLen
        }

        val text = String(raw, startOffset, (endOffset - startOffset).coerceAtLeast(0), Charsets.ISO_8859_1)
            .trim('\u0000', ' ', '\r', '\n', '\t')
        if (text.isEmpty()) return null

        var mfg: String? = null
        var mdl: String? = null
        var cmd: String? = null
        var cls: String? = null

        for (token in text.split(';')) {
            val sep = token.indexOf(':')
            if (sep <= 0) continue
            val k = token.substring(0, sep).trim().uppercase(Locale.US)
            val v = token.substring(sep + 1).trim()
            if (v.isEmpty()) continue
            when (k) {
                "MFG", "MANUFACTURER" -> if (mfg == null) mfg = v
                "MDL", "MODEL" -> if (mdl == null) mdl = v
                "CMD", "COMMAND SET" -> if (cmd == null) cmd = v
                "CLS", "CLASS" -> if (cls == null) cls = v
            }
        }

        return Ieee1284Info(
            raw = text,
            manufacturer = mfg,
            model = mdl,
            commandSet = cmd,
            deviceClass = cls,
        )
    }

    /**
     * Decodes USB Printer Class GET_PORT_STATUS (0xA1, 0x01) byte:
     *  - Bit 5 (0x20): 1 = Paper Empty
     *  - Bit 4 (0x10): 1 = Selected / Online
     *  - Bit 3 (0x08): 1 = Not Error (0 = Error)
     */
    fun decodePortStatus(statusByte: Int): PrinterPortStatus {
        val b = statusByte and 0xFF
        return PrinterPortStatus(
            rawByte = b,
            paperEmpty = (b and 0x20) != 0,
            selected = (b and 0x10) != 0,
            noError = (b and 0x08) != 0,
        )
    }

    fun formatClassLabel(cls: Int): String = when (cls) {
        0x00 -> "Per-If (0x00)"
        0x01 -> "Audio (0x01)"
        0x02 -> "CDC (0x02)"
        0x03 -> "HID (0x03)"
        0x06 -> "Imaging (0x06)"
        0x07 -> "Printer (0x07)"
        0x08 -> "Storage (0x08)"
        0x09 -> "Hub (0x09)"
        0x0E -> "Video (0x0E)"
        0xE0 -> "Wireless (0xE0)"
        0xFF -> "Vendor (0xFF)"
        else -> String.format(Locale.US, "Class 0x%02X", cls)
    }
}
