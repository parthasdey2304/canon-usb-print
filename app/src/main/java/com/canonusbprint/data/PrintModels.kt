package com.canonusbprint.data

import java.io.File

enum class PrintSideMode {
    SINGLE_SIDED,
    DOUBLE_SIDED,
}

enum class PageOrientation {
    AUTO,
    PORTRAIT,
    LANDSCAPE,
}

enum class ResolvedOrientation {
    PORTRAIT,
    LANDSCAPE,
}

enum class DuplexBinding(val pjlValue: String, val displayLabel: String) {
    LONG_EDGE("LONGEDGE", "Long-Edge (Book Flip)"),
    SHORT_EDGE("SHORTEDGE", "Short-Edge (Calendar / Side Flip)"),
}

enum class DitherMode(val label: String) {
    THRESHOLD("Text Threshold"),
    FLOYD_STEINBERG("Photo Dither (F-S)"),
}

enum class OutputLanguage(val label: String, val pjlLanguage: String) {
    PCL5E("PCL 5e Raster (Default)", "PCL"),
    POSTSCRIPT("PostScript (PS Board)", "POSTSCRIPT"),
    RAW_PDF("Raw PDF Direct", "PDF"),
}

enum class PaperSize(
    val label: String,
    val pclCode: Int,
    val widthInches: Float,
    val heightInches: Float,
    val widthPts: Int,
    val heightPts: Int,
) {
    A4("A4 (210×297 mm)", 26, 8.27f, 11.69f, 595, 842),
    LETTER("Letter (8.5×11 in)", 2, 8.5f, 11.0f, 612, 792),
}

data class ResolvedDuplexPlan(
    val orientation: ResolvedOrientation,
    val binding: DuplexBinding?,
    val evenPageRotate180: Boolean,
) {
    val pjlDuplexLine: String
        get() = if (binding == null) "@PJL SET DUPLEX=OFF" else "@PJL SET DUPLEX=ON"

    val pjlBindingLine: String?
        get() = binding?.let { "@PJL SET BINDING=${it.pjlValue}" }
}

/**
 * Strictly enforces the Canon iR3225 / iR3235 auto-binding rule:
 *  - Landscape (width > height, or Landscape selected) -> SHORTEDGE
 *  - Portrait (height >= width, or Portrait selected) -> LONGEDGE
 */
fun resolveDuplexPlan(
    sideMode: PrintSideMode,
    requestedOrientation: PageOrientation,
    pageWidth: Int,
    pageHeight: Int,
    evenPageFlip180: Boolean,
): ResolvedDuplexPlan {
    val resolvedOrientation = when (requestedOrientation) {
        PageOrientation.PORTRAIT -> ResolvedOrientation.PORTRAIT
        PageOrientation.LANDSCAPE -> ResolvedOrientation.LANDSCAPE
        PageOrientation.AUTO ->
            if (pageWidth > pageHeight) ResolvedOrientation.LANDSCAPE
            else ResolvedOrientation.PORTRAIT
    }
    val binding = when (sideMode) {
        PrintSideMode.SINGLE_SIDED -> null
        PrintSideMode.DOUBLE_SIDED -> when (resolvedOrientation) {
            ResolvedOrientation.LANDSCAPE -> DuplexBinding.SHORT_EDGE
            ResolvedOrientation.PORTRAIT -> DuplexBinding.LONG_EDGE
        }
    }
    return ResolvedDuplexPlan(
        orientation = resolvedOrientation,
        binding = binding,
        evenPageRotate180 = sideMode == PrintSideMode.DOUBLE_SIDED && evenPageFlip180,
    )
}

enum class UsbConnectionStatus {
    DISCONNECTED,
    PERMISSION_REQUIRED,
    CONNECTED,
    ERROR,
}

data class Ieee1284Info(
    val raw: String,
    val manufacturer: String? = null,
    val model: String? = null,
    val commandSet: String? = null,
    val deviceClass: String? = null,
) {
    val bestName: String?
        get() = when {
            !model.isNullOrBlank() && !manufacturer.isNullOrBlank() &&
                !model.startsWith(manufacturer, ignoreCase = true) -> "$manufacturer $model"
            !model.isNullOrBlank() -> model
            !manufacturer.isNullOrBlank() -> manufacturer
            else -> null
        }
}

data class PrinterPortStatus(
    val rawByte: Int,
    val paperEmpty: Boolean,
    val selected: Boolean,
    val noError: Boolean,
) {
    val hasWarning: Boolean
        get() = paperEmpty || !noError || !selected

    val summary: String
        get() {
            val parts = mutableListOf<String>()
            if (paperEmpty) parts.add("PAPER OUT")
            if (!noError) parts.add("PRINTER ERROR")
            if (!selected) parts.add("OFFLINE")
            return if (parts.isEmpty()) "Online & Ready" else parts.joinToString(" • ")
        }
}

data class UsbDeviceSnapshot(
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val vendorLabel: String?,
    val productName: String?,
    val manufacturerName: String?,
    val deviceClass: Int,
    val deviceSubclass: Int,
    val deviceProtocol: Int,
    val interfaceSummary: String,
    val matchTier: Int?,
    val tierLabel: String?,
    val maxPacketSize: Int?,
    val chunkSizeBytes: Int?,
    val hasPermission: Boolean,
    val hasBulkOut: Boolean,
    val isSelected: Boolean = false,
) {
    val displayTitle: String
        get() = when {
            !productName.isNullOrBlank() && !manufacturerName.isNullOrBlank() &&
                !productName.startsWith(manufacturerName, ignoreCase = true) -> "$manufacturerName $productName"
            !productName.isNullOrBlank() -> productName
            !vendorLabel.isNullOrBlank() -> "$vendorLabel USB Device"
            else -> String.format(java.util.Locale.US, "USB %04X:%04X", vendorId, productId)
        }
}

data class UsbPrinterInfo(
    val status: UsbConnectionStatus = UsbConnectionStatus.DISCONNECTED,
    val deviceName: String? = null,
    val displayName: String = "No Printer Connected",
    val vendorId: Int? = null,
    val productId: Int? = null,
    val vendorLabel: String? = null,
    val detail: String = "Connect Canon iR3225 / iR3235 via USB OTG cable",
    val interfaceSummary: String? = null,
    val matchTier: Int? = null,
    val tierLabel: String? = null,
    val chunkSizeBytes: Int? = null,
    val ieee1284: Ieee1284Info? = null,
    val portStatus: PrinterPortStatus? = null,
    val allDeviceCount: Int = 0,
    val hasUsbHostFeature: Boolean = true,
    val apiLevel: Int = 0,
    val isManualSelection: Boolean = false,
)

data class LoadedDocument(
    val displayName: String,
    val sourceExtension: String,
    val pdfFile: File,
    val pageCount: Int,
    val firstPageWidth: Int,
    val firstPageHeight: Int,
    val conversionNotice: String? = null,
    val kitkatRawPdfFallback: Boolean = false,
)

data class PrintJobSettings(
    val sideMode: PrintSideMode = PrintSideMode.DOUBLE_SIDED,
    val orientation: PageOrientation = PageOrientation.AUTO,
    val copies: Int = 1,
    val pageRangeInput: String = "",
    val evenPageFlip180: Boolean = false,
    val ditherMode: DitherMode = DitherMode.THRESHOLD,
    val outputLanguage: OutputLanguage = OutputLanguage.PCL5E,
    val paperSize: PaperSize = PaperSize.A4,
    val dpi: Int = 300,
)

data class PrintProgress(
    val isPrinting: Boolean = false,
    val currentPage: Int = 0,
    val totalPages: Int = 0,
    val bytesSent: Long = 0L,
    val statusMessage: String = "",
) {
    val fraction: Float
        get() = if (totalPages <= 0) 0f else (currentPage.toFloat() / totalPages.toFloat()).coerceIn(0f, 1f)
}
