package com.canonusbprint.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.canonusbprint.convert.OfficeToPdfConverter
import com.canonusbprint.data.DitherMode
import com.canonusbprint.data.LoadedDocument
import com.canonusbprint.data.OutputLanguage
import com.canonusbprint.data.PageOrientation
import com.canonusbprint.data.PaperSize
import com.canonusbprint.data.PrintJobSettings
import com.canonusbprint.data.PrintProgress
import com.canonusbprint.data.PrintSideMode
import com.canonusbprint.data.ResolvedDuplexPlan
import com.canonusbprint.data.UsbPrinterInfo
import com.canonusbprint.data.resolveDuplexPlan
import com.canonusbprint.pdl.PageRangeParser
import com.canonusbprint.pdl.PclRasterEncoder
import com.canonusbprint.usb.UsbPrinterManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class PreviewPair(
    val pairIndex: Int = 0,
    val totalPairs: Int = 0,
    val frontPageNumber: Int? = null,
    val backPageNumber: Int? = null,
    val frontBitmap: Bitmap? = null,
    val backBitmap: Bitmap? = null,
    val backRotated180: Boolean = false,
)

data class PrintUiState(
    val document: LoadedDocument? = null,
    val isConverting: Boolean = false,
    val conversionStatus: String = "",
    val settings: PrintJobSettings = PrintJobSettings(),
    val duplexPlan: ResolvedDuplexPlan = resolveDuplexPlan(
        sideMode = PrintSideMode.DOUBLE_SIDED,
        requestedOrientation = PageOrientation.AUTO,
        pageWidth = 595,
        pageHeight = 842,
        evenPageFlip180 = false,
    ),
    val previewPair: PreviewPair = PreviewPair(),
    val progress: PrintProgress = PrintProgress(),
    val errorMessage: String? = null,
    val statusBannerMessage: String? = null,
    val showSettingsDialog: Boolean = false,
)

class PrintViewModel(application: Application) : AndroidViewModel(application) {

    val usbManager = UsbPrinterManager(application.applicationContext)
    private val converter = OfficeToPdfConverter(application.applicationContext)

    val printerInfo: StateFlow<UsbPrinterInfo> = usbManager.printerInfo

    private val _uiState = MutableStateFlow(PrintUiState())
    val uiState: StateFlow<PrintUiState> = _uiState.asStateFlow()

    private var printJob: Job? = null
    private var currentPairIndex = 0

    init {
        usbManager.register()
    }

    override fun onCleared() {
        printJob?.cancel()
        recyclePreviewBitmaps()
        usbManager.close()
        super.onCleared()
    }

    fun refreshPrinters() = usbManager.refreshPrinters(autoRequestPermission = false)

    fun requestUsbPermission() = usbManager.requestPermission()

    fun dismissMessages() {
        _uiState.update { it.copy(errorMessage = null, statusBannerMessage = null) }
    }

    fun setShowSettings(show: Boolean) {
        _uiState.update { it.copy(showSettingsDialog = show) }
    }

    fun onFileSelected(uri: Uri) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isConverting = true,
                    conversionStatus = "Opening document...",
                    errorMessage = null,
                    statusBannerMessage = null,
                )
            }
            runCatching {
                converter.ingest(uri, _uiState.value.settings.paperSize) { msg ->
                    _uiState.update { it.copy(conversionStatus = msg) }
                }
            }.onSuccess { doc ->
                currentPairIndex = 0
                val plan = computePlan(doc, _uiState.value.settings)
                _uiState.update {
                    it.copy(
                        document = doc,
                        isConverting = false,
                        conversionStatus = "",
                        duplexPlan = plan,
                        statusBannerMessage = doc.conversionNotice
                            ?: "Loaded ${doc.displayName} (${doc.pageCount} page(s)).",
                    )
                }
                loadPreviewPair(0)
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isConverting = false,
                        conversionStatus = "",
                        errorMessage = err.message ?: "Failed to load document.",
                    )
                }
            }
        }
    }

    fun setSideMode(mode: PrintSideMode) = updateSettings { it.copy(sideMode = mode) }

    fun setOrientation(orientation: PageOrientation) = updateSettings { it.copy(orientation = orientation) }

    fun setCopies(copies: Int) = updateSettings { it.copy(copies = copies.coerceIn(1, 99)) }

    fun setPageRange(range: String) = updateSettings { it.copy(pageRangeInput = range) }

    fun setEvenPageFlip180(enabled: Boolean) = updateSettings { it.copy(evenPageFlip180 = enabled) }

    fun setDitherMode(mode: DitherMode) = updateSettings { it.copy(ditherMode = mode) }

    fun setOutputLanguage(lang: OutputLanguage) = updateSettings { it.copy(outputLanguage = lang) }

    fun setPaperSize(paper: PaperSize) = updateSettings { it.copy(paperSize = paper) }

    fun setDpi(dpi: Int) = updateSettings { it.copy(dpi = dpi) }

    private fun updateSettings(transform: (PrintJobSettings) -> PrintJobSettings) {
        val newSettings = transform(_uiState.value.settings)
        val plan = computePlan(_uiState.value.document, newSettings)
        _uiState.update { it.copy(settings = newSettings, duplexPlan = plan, errorMessage = null) }
        if (_uiState.value.document != null) {
            loadPreviewPair(currentPairIndex)
        }
    }

    fun previousPreviewPair() {
        if (currentPairIndex > 0) {
            currentPairIndex--
            loadPreviewPair(currentPairIndex)
        }
    }

    fun nextPreviewPair() {
        val maxIdx = (_uiState.value.previewPair.totalPairs - 1).coerceAtLeast(0)
        if (currentPairIndex < maxIdx) {
            currentPairIndex++
            loadPreviewPair(currentPairIndex)
        }
    }

    private fun computePlan(doc: LoadedDocument?, settings: PrintJobSettings): ResolvedDuplexPlan {
        val w = doc?.firstPageWidth ?: settings.paperSize.widthPts
        val h = doc?.firstPageHeight ?: settings.paperSize.heightPts
        return resolveDuplexPlan(
            sideMode = settings.sideMode,
            requestedOrientation = settings.orientation,
            pageWidth = w,
            pageHeight = h,
            evenPageFlip180 = settings.evenPageFlip180,
        )
    }

    private fun loadPreviewPair(requestedPair: Int) {
        val state = _uiState.value
        val doc = state.document ?: return
        val settings = state.settings
        val plan = state.duplexPlan

        viewModelScope.launch {
            val pagesResult = PageRangeParser.parse(settings.pageRangeInput, doc.pageCount)
            val indices = pagesResult.getOrElse { (0 until doc.pageCount).toList() }
            val step = if (settings.sideMode == PrintSideMode.DOUBLE_SIDED) 2 else 1
            val totalPairs = ((indices.size + step - 1) / step).coerceAtLeast(1)
            val safePair = requestedPair.coerceIn(0, totalPairs - 1)
            currentPairIndex = safePair

            val frontIdx = indices.getOrNull(safePair * step)
            val backIdx = if (step == 2) indices.getOrNull(safePair * step + 1) else null

            val rendered = withContext(Dispatchers.IO) {
                renderPreviewThumbnails(
                    file = doc.pdfFile,
                    frontIdx = frontIdx,
                    backIdx = backIdx,
                    backRotate180 = plan.evenPageRotate180,
                )
            }

            recyclePreviewBitmaps()
            _uiState.update {
                it.copy(
                    previewPair = PreviewPair(
                        pairIndex = safePair,
                        totalPairs = totalPairs,
                        frontPageNumber = frontIdx?.plus(1),
                        backPageNumber = backIdx?.plus(1),
                        frontBitmap = rendered.first,
                        backBitmap = rendered.second,
                        backRotated180 = plan.evenPageRotate180,
                    )
                )
            }
        }
    }

    private fun renderPreviewThumbnails(
        file: File,
        frontIdx: Int?,
        backIdx: Int?,
        backRotate180: Boolean,
    ): Pair<Bitmap?, Bitmap?> {
        return runCatching {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    val front = frontIdx?.let { renderThumb(renderer, it, false) }
                    val back = backIdx?.let { renderThumb(renderer, it, backRotate180) }
                    front to back
                }
            }
        }.getOrDefault(null to null)
    }

    private fun renderThumb(renderer: PdfRenderer, pageIndex: Int, rotate180: Boolean): Bitmap {
        renderer.openPage(pageIndex).use { page ->
            val maxSide = 420f
            val scale = minOf(maxSide / page.width.toFloat(), maxSide / page.height.toFloat())
            val w = (page.width * scale).toInt().coerceAtLeast(1)
            val h = (page.height * scale).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            Canvas(bmp).drawColor(Color.WHITE)
            val matrix = if (rotate180) {
                Matrix().apply {
                    postScale(scale, scale)
                    postRotate(180f, w / 2f, h / 2f)
                }
            } else {
                Matrix().apply { postScale(scale, scale) }
            }
            page.render(bmp, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return bmp
        }
    }

    private fun recyclePreviewBitmaps() {
        val old = _uiState.value.previewPair
        old.frontBitmap?.let { if (!it.isRecycled) it.recycle() }
        old.backBitmap?.let { if (!it.isRecycled) it.recycle() }
    }

    fun startPrint() {
        val state = _uiState.value
        val doc = state.document ?: run {
            _uiState.update { it.copy(errorMessage = "Select a PDF, Word, or PowerPoint file first.") }
            return
        }
        val pageIndices = PageRangeParser.parse(state.settings.pageRangeInput, doc.pageCount)
            .getOrElse { err ->
                _uiState.update { it.copy(errorMessage = err.message) }
                return
            }

        printJob?.cancel()
        printJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    errorMessage = null,
                    statusBannerMessage = null,
                    progress = PrintProgress(
                        isPrinting = true,
                        currentPage = 0,
                        totalPages = pageIndices.size,
                        bytesSent = 0L,
                        statusMessage = "Opening USB OTG printer stream...",
                    ),
                )
            }
            try {
                usbManager.streamJob(
                    onBytesSent = { sent ->
                        _uiState.update { s ->
                            s.copy(progress = s.progress.copy(bytesSent = sent))
                        }
                    },
                ) { outStream ->
                    PclRasterEncoder.encodePdfToStream(
                        pdfFile = doc.pdfFile,
                        pageIndices = pageIndices,
                        settings = state.settings,
                        jobName = doc.displayName,
                        output = outStream,
                        onPageProgress = { cur, total, msg ->
                            _uiState.update { s ->
                                s.copy(
                                    progress = s.progress.copy(
                                        currentPage = cur,
                                        totalPages = total,
                                        statusMessage = msg,
                                    )
                                )
                            }
                        },
                    )
                }
                val sentKb = _uiState.value.progress.bytesSent / 1024
                _uiState.update {
                    it.copy(
                        progress = PrintProgress(isPrinting = false),
                        statusBannerMessage = "Print job sent (${pageIndices.size} page(s), $sentKb KB) • ${it.duplexPlan.pjlDuplexLine}",
                    )
                }
            } catch (_: CancellationException) {
                _uiState.update {
                    it.copy(
                        progress = PrintProgress(isPrinting = false),
                        statusBannerMessage = "Print job cancelled.",
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        progress = PrintProgress(isPrinting = false),
                        errorMessage = e.message ?: "Printing failed — check USB connection & printer status.",
                    )
                }
            }
        }
    }

    fun cancelPrint() {
        printJob?.cancel()
    }

    fun exportTestPrn(destUri: Uri) {
        val state = _uiState.value
        val doc = state.document ?: run {
            _uiState.update { it.copy(errorMessage = "Select a file before exporting a PRN test job.") }
            return
        }
        val pageIndices = PageRangeParser.parse(state.settings.pageRangeInput, doc.pageCount)
            .getOrElse { err ->
                _uiState.update { it.copy(errorMessage = err.message) }
                return
            }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    errorMessage = null,
                    progress = PrintProgress(
                        isPrinting = true,
                        totalPages = pageIndices.size,
                        statusMessage = "Exporting PRN test file...",
                    ),
                )
            }
            runCatching {
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openOutputStream(destUri)?.use { out ->
                        PclRasterEncoder.encodePdfToStream(
                            pdfFile = doc.pdfFile,
                            pageIndices = pageIndices,
                            settings = state.settings,
                            jobName = doc.displayName,
                            output = out,
                            onPageProgress = { cur, total, msg ->
                                _uiState.update { s ->
                                    s.copy(progress = s.progress.copy(currentPage = cur, totalPages = total, statusMessage = msg))
                                }
                            },
                        )
                    } ?: error("Could not open output file.")
                }
            }.onSuccess {
                _uiState.update {
                    it.copy(
                        progress = PrintProgress(isPrinting = false),
                        statusBannerMessage = "Saved PRN test job (${it.settings.outputLanguage.label}) for inspection.",
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        progress = PrintProgress(isPrinting = false),
                        errorMessage = err.message ?: "PRN export failed.",
                    )
                }
            }
        }
    }
}
