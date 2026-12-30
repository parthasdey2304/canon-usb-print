package com.canonusbprint

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.canonusbprint.convert.OfficeToPdfConverter
import com.canonusbprint.data.DitherMode
import com.canonusbprint.data.LoadedDocument
import com.canonusbprint.data.OutputLanguage
import com.canonusbprint.data.PageOrientation
import com.canonusbprint.data.PaperSize
import com.canonusbprint.data.PrintJobSettings
import com.canonusbprint.data.PrintProgress
import com.canonusbprint.data.PrintSideMode
import com.canonusbprint.data.UsbConnectionStatus
import com.canonusbprint.data.UsbDeviceSnapshot
import com.canonusbprint.data.UsbPrinterInfo
import com.canonusbprint.data.resolveDuplexPlan
import com.canonusbprint.pdl.PageRangeParser
import com.canonusbprint.pdl.PclRasterEncoder
import com.canonusbprint.ui.DuplexDiagramView
import com.canonusbprint.usb.UsbPrinterManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.util.Locale

/**
 * Pure programmatic Android Activity (zero Compose/Material3/AppCompat dependency)
 * so Canon USB Print v2.0.0 installs and runs smoothly from Android 4.4 KitKat (API 19)
 * through Android 15/16 (API 35/36) with zero external Canon companion app required.
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_OPEN_DOCUMENT = 1001
        private const val REQ_EXPORT_PRN = 1002

        private val NEO_BG = Color.parseColor("#0D0F12")
        private val NEO_SURFACE = Color.parseColor("#161A20")
        private val NEO_SURFACE_ALT = Color.parseColor("#1E242D")
        private val NEO_BORDER = Color.parseColor("#3A4252")
        private val NEO_YELLOW = Color.parseColor("#FFD60A")
        private val NEO_GREEN = Color.parseColor("#00E676")
        private val NEO_RED = Color.parseColor("#FF3B30")
        private val NEO_CYAN = Color.parseColor("#38BDF8")
        private val NEO_WHITE = Color.WHITE
        private val NEO_MUTED = Color.parseColor("#B4BDCB")
        private val NEO_BLACK = Color.BLACK
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var usbManager: UsbPrinterManager
    private lateinit var converter: OfficeToPdfConverter

    private var document: LoadedDocument? = null
    private var settings = PrintJobSettings()
    private var progress = PrintProgress()
    private var previewPairIndex = 0
    private var bannerMessage: String? = null
    private var bannerIsError = false
    private var isConverting = false
    private var activeJob: Job? = null
    private var thumbJob: Job? = null
    private var frontThumb: Bitmap? = null
    private var backThumb: Bitmap? = null
    private var latestPrinter = UsbPrinterInfo()
    private var latestDevices: List<UsbDeviceSnapshot> = emptyList()
    private var latestLogs: List<String> = emptyList()
    private var diagnosticsDialog: AlertDialog? = null
    private var diagnosticsRefreshFn: (() -> Unit)? = null

    // Dynamic UI references
    private lateinit var usbCard: LinearLayout
    private lateinit var usbStatusDot: TextView
    private lateinit var usbTitleView: TextView
    private lateinit var usbDetailView: TextView
    private lateinit var usbPortWarnView: TextView
    private lateinit var allowBtn: Button
    private lateinit var testPageBtn: Button
    private lateinit var bannerCard: LinearLayout
    private lateinit var bannerTextView: TextView
    private lateinit var fileInfoView: TextView
    private lateinit var convertingBar: ProgressBar
    private lateinit var duplexDiagram: DuplexDiagramView
    private lateinit var pairLabelView: TextView
    private lateinit var prevPairBtn: Button
    private lateinit var nextPairBtn: Button
    private lateinit var pjlChipView: TextView
    private lateinit var singleBtn: Button
    private lateinit var duplexBtn: Button
    private lateinit var orientAutoBtn: Button
    private lateinit var orientPortBtn: Button
    private lateinit var orientLandBtn: Button
    private lateinit var ditherThreshBtn: Button
    private lateinit var ditherFsBtn: Button
    private lateinit var copiesValueView: TextView
    private lateinit var pageRangeInput: EditText
    private lateinit var flip180Switch: Switch
    private lateinit var printBtn: Button
    private lateinit var cancelBtn: Button
    private lateinit var printProgressBar: ProgressBar
    private lateinit var printStatusView: TextView

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        usbManager = UsbPrinterManager(applicationContext)
        converter = OfficeToPdfConverter(applicationContext)

        setContentView(buildRootView())
        usbManager.register()
        usbManager.handleIntent(intent)

        uiScope.launch {
            usbManager.printerInfo.collectLatest { info ->
                latestPrinter = info
                renderUsbBanner(info)
                diagnosticsRefreshFn?.invoke()
            }
        }
        uiScope.launch {
            usbManager.allDevices.collectLatest { list ->
                latestDevices = list
                diagnosticsRefreshFn?.invoke()
            }
        }
        uiScope.launch {
            usbManager.logs.collectLatest { lines ->
                latestLogs = lines
                diagnosticsRefreshFn?.invoke()
            }
        }

        renderAll()
    }

    override fun onResume() {
        super.onResume()
        usbManager.refreshPrinters(autoRequestPermission = true, forceProbe = false)
        usbManager.startPolling()
    }

    override fun onPause() {
        usbManager.stopPolling()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        usbManager.handleIntent(intent)
    }

    override fun onDestroy() {
        activeJob?.cancel()
        thumbJob?.cancel()
        recycleThumbs()
        diagnosticsDialog?.dismiss()
        usbManager.close()
        uiScope.cancel()
        super.onDestroy()
    }

    // ─────────────────────────── UI CONSTRUCTION ───────────────────────────

    private fun buildRootView(): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NEO_BG)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        // Fixed top app bar
        outer.addView(buildHeaderBar())

        // Scrollable content area
        val scroll = ScrollView(this).apply {
            isFillViewport = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(16))
        }

        content.addView(buildUsbBannerCard(), cardMargins())
        content.addView(buildAlertBannerCard(), cardMargins())
        content.addView(buildFileCard(), cardMargins())
        content.addView(buildPreviewCard(), cardMargins())
        content.addView(buildControlsCard(), cardMargins())

        scroll.addView(content)
        outer.addView(scroll)

        // Sticky bottom Print bar
        outer.addView(buildPrintFooterBar())
        return outer
    }

    private fun buildHeaderBar(): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(NEO_SURFACE)
            setPadding(dp(12), dp(10), dp(12), dp(10))

            val titleCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val titleRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleRow.addView(
                makeText("CANON USB PRINT", 16f, NEO_WHITE, bold = true)
            )
            titleRow.addView(
                makeText(" v2.0 ", 10f, NEO_BLACK, bold = true, mono = true).apply {
                    background = flatBox(NEO_YELLOW, NEO_BLACK, 1)
                    setPadding(dp(4), dp(1), dp(4), dp(1))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { leftMargin = dp(8) }
                }
            )
            titleCol.addView(titleRow)
            titleCol.addView(
                makeText("Standalone OTG • KitKat (API 19) → Android 16", 10.5f, NEO_MUTED, mono = true)
            )
            addView(titleCol)

            addView(
                makeButton("DIAG", NEO_SURFACE_ALT, NEO_CYAN, NEO_CYAN) { showDiagnosticsDialog() }.apply {
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    textSize = 11f
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        dp(36),
                    ).apply { rightMargin = dp(6) }
                }
            )
            addView(
                makeButton("SET", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) { showSettingsDialog() }.apply {
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    textSize = 11f
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        dp(36),
                    )
                }
            )
        }
    }

    private fun buildUsbBannerCard(): View {
        usbCard = neoCard(NEO_SURFACE, NEO_BORDER)
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        usbStatusDot = makeText("●", 16f, NEO_RED, bold = true).apply {
            setPadding(0, 0, dp(8), 0)
        }
        topRow.addView(usbStatusDot)
        usbTitleView = makeText("Disconnected", 14.5f, NEO_WHITE, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(usbTitleView)
        usbCard.addView(topRow)

        usbDetailView = makeText("Attach Canon iR3225 / iR3235 via USB OTG cable.", 11.5f, NEO_MUTED, mono = true).apply {
            setPadding(0, dp(4), 0, 0)
        }
        usbCard.addView(usbDetailView)

        usbPortWarnView = makeText("", 11.5f, NEO_RED, bold = true, mono = true).apply {
            visibility = View.GONE
            setPadding(0, dp(4), 0, 0)
        }
        usbCard.addView(usbPortWarnView)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        allowBtn = makeButton("ALLOW USB", NEO_YELLOW, NEO_BLACK, NEO_BLACK) {
            usbManager.requestPermission()
        }.apply {
            visibility = View.GONE
            layoutParams = weightBtnParams(rightMarginDp = 6)
        }
        testPageBtn = makeButton("TEST PAGE", NEO_GREEN, NEO_BLACK, NEO_BLACK) {
            sendQuickTestPage()
        }.apply {
            layoutParams = weightBtnParams(rightMarginDp = 6)
        }
        val refreshBtn = makeButton("REFRESH", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {
            usbManager.refreshPrinters(autoRequestPermission = true, forceProbe = true)
        }.apply {
            layoutParams = weightBtnParams(rightMarginDp = 0)
        }

        btnRow.addView(allowBtn)
        btnRow.addView(testPageBtn)
        btnRow.addView(refreshBtn)
        usbCard.addView(btnRow)
        return usbCard
    }

    private fun buildAlertBannerCard(): View {
        bannerCard = neoCard(NEO_SURFACE_ALT, NEO_YELLOW).apply {
            visibility = View.GONE
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bannerTextView = makeText("", 12f, NEO_WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(bannerTextView)
        row.addView(
            makeButton("×", NEO_SURFACE, NEO_WHITE, NEO_BORDER) {
                bannerMessage = null
                renderBanner()
            }.apply {
                textSize = 14f
                setPadding(dp(8), dp(2), dp(8), dp(2))
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { leftMargin = dp(8) }
            }
        )
        bannerCard.addView(row)
        return bannerCard
    }

    private fun buildFileCard(): View {
        val card = neoCard(NEO_SURFACE, NEO_BORDER)
        card.addView(makeText("1. DOCUMENT", 11f, NEO_YELLOW, bold = true, mono = true))
        card.addView(
            makeButton("SELECT FILE (PDF / DOC / DOCX / PPT / PPTX)", NEO_YELLOW, NEO_BLACK, NEO_BLACK) {
                launchFilePicker()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(46),
                ).apply { topMargin = dp(8) }
            }
        )
        convertingBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(8),
            ).apply { topMargin = dp(8) }
        }
        card.addView(convertingBar)
        fileInfoView = makeText("No file selected. 100% offline conversion & streaming.", 12f, NEO_MUTED, mono = true).apply {
            setPadding(0, dp(8), 0, 0)
        }
        card.addView(fileInfoView)
        return card
    }

    private fun buildPreviewCard(): View {
        val card = neoCard(NEO_SURFACE, NEO_BORDER)
        val hdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hdr.addView(
            makeText("2. DUPLEX PREVIEW", 11f, NEO_YELLOW, bold = true, mono = true).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        prevPairBtn = makeButton("◀", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {
            if (previewPairIndex > 0) {
                previewPairIndex--
                refreshPreviewThumbnails()
                renderPreview()
            }
        }.apply {
            setPadding(dp(8), dp(2), dp(8), dp(2))
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(30)).apply { rightMargin = dp(4) }
        }
        pairLabelView = makeText("Sheet 1", 10.5f, NEO_MUTED, mono = true).apply {
            setPadding(dp(4), 0, dp(4), 0)
        }
        nextPairBtn = makeButton("▶", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {
            val totalPairs = maxPairCount()
            if (previewPairIndex < totalPairs - 1) {
                previewPairIndex++
                refreshPreviewThumbnails()
                renderPreview()
            }
        }.apply {
            setPadding(dp(8), dp(2), dp(8), dp(2))
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(30)).apply { leftMargin = dp(4) }
        }
        hdr.addView(prevPairBtn)
        hdr.addView(pairLabelView)
        hdr.addView(nextPairBtn)
        card.addView(hdr)

        duplexDiagram = DuplexDiagramView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(150),
            ).apply { topMargin = dp(6) }
        }
        card.addView(duplexDiagram)

        pjlChipView = makeText("", 11f, NEO_CYAN, bold = true, mono = true).apply {
            background = flatBox(NEO_BG, NEO_CYAN, 1)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
        }
        card.addView(pjlChipView)
        return card
    }

    private fun buildControlsCard(): View {
        val card = neoCard(NEO_SURFACE, NEO_BORDER)
        card.addView(makeText("3. PRINT & DUPLEX CONTROLS", 11f, NEO_YELLOW, bold = true, mono = true))

        // Side mode
        card.addView(sectionLabel("Sides"))
        val sideRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        singleBtn = makeButton("SINGLE-SIDED", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {
            settings = settings.copy(sideMode = PrintSideMode.SINGLE_SIDED)
            previewPairIndex = 0
            refreshPreviewThumbnails()
            renderAll()
        }.apply { layoutParams = weightBtnParams(rightMarginDp = 6) }
        duplexBtn = makeButton("DOUBLE-SIDED", NEO_YELLOW, NEO_BLACK, NEO_BLACK) {
            settings = settings.copy(sideMode = PrintSideMode.DOUBLE_SIDED)
            previewPairIndex = 0
            refreshPreviewThumbnails()
            renderAll()
        }.apply { layoutParams = weightBtnParams(rightMarginDp = 0) }
        sideRow.addView(singleBtn)
        sideRow.addView(duplexBtn)
        card.addView(sideRow)

        // Orientation
        card.addView(sectionLabel("Orientation (Auto sets SHORTEDGE on Landscape, LONGEDGE on Portrait)"))
        val orientRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        orientAutoBtn = makeButton("AUTO", NEO_YELLOW, NEO_BLACK, NEO_BLACK) {
            settings = settings.copy(orientation = PageOrientation.AUTO)
            renderAll()
        }.apply { layoutParams = weightBtnParams(rightMarginDp = 5) }
        orientPortBtn = makeButton("PORTRAIT", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {
            settings = settings.copy(orientation = PageOrientation.PORTRAIT)
            renderAll()
        }.apply { layoutParams = weightBtnParams(rightMarginDp = 5) }
        orientLandBtn = makeButton("LANDSCAPE", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {
            settings = settings.copy(orientation = PageOrientation.LANDSCAPE)
            renderAll()
        }.apply { layoutParams = weightBtnParams(rightMarginDp = 0) }
        orientRow.addView(orientAutoBtn)
        orientRow.addView(orientPortBtn)
        orientRow.addView(orientLandBtn)
        card.addView(orientRow)

        // Dither mode
        card.addView(sectionLabel("1-Bit Monochrome Mode"))
        val ditherRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ditherThreshBtn = makeButton("TEXT THRESHOLD", NEO_YELLOW, NEO_BLACK, NEO_BLACK) {
            settings = settings.copy(ditherMode = DitherMode.THRESHOLD)
            renderToggleStates()
        }.apply { layoutParams = weightBtnParams(rightMarginDp = 6) }
        ditherFsBtn = makeButton("PHOTO DITHER (F-S)", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {
            settings = settings.copy(ditherMode = DitherMode.FLOYD_STEINBERG)
            renderToggleStates()
        }.apply { layoutParams = weightBtnParams(rightMarginDp = 0) }
        ditherRow.addView(ditherThreshBtn)
        ditherRow.addView(ditherFsBtn)
        card.addView(ditherRow)

        // Copies & Page Range
        val metaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        val copiesCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f)
                .apply { rightMargin = dp(8) }
        }
        copiesCol.addView(makeText("COPIES", 10.5f, NEO_MUTED, mono = true))
        val stepper = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) }
        }
        stepper.addView(
            makeButton("−", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {
                settings = settings.copy(copies = (settings.copies - 1).coerceAtLeast(1))
                copiesValueView.text = settings.copies.toString()
            }.apply { layoutParams = LinearLayout.LayoutParams(dp(40), dp(38)) }
        )
        copiesValueView = makeText("1", 15f, NEO_WHITE, bold = true, mono = true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
        }
        stepper.addView(copiesValueView)
        stepper.addView(
            makeButton("+", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {
                settings = settings.copy(copies = (settings.copies + 1).coerceAtMost(99))
                copiesValueView.text = settings.copies.toString()
            }.apply { layoutParams = LinearLayout.LayoutParams(dp(40), dp(38)) }
        )
        copiesCol.addView(stepper)
        metaRow.addView(copiesCol)

        val rangeCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f)
        }
        rangeCol.addView(makeText("PAGE RANGE (empty = all)", 10.5f, NEO_MUTED, mono = true))
        pageRangeInput = EditText(this).apply {
            hint = "e.g. 1-4, 6"
            setHintTextColor(NEO_MUTED)
            setTextColor(NEO_WHITE)
            textSize = 13f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            background = flatBox(NEO_BG, NEO_BORDER, 2)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(38),
            ).apply { topMargin = dp(4) }
        }
        rangeCol.addView(pageRangeInput)
        metaRow.addView(rangeCol)
        card.addView(metaRow)

        // 180° even-page failsafe switch
        flip180Switch = Switch(this).apply {
            text = "180° Even-Page Flip Failsafe (software rotate back pages)"
            setTextColor(NEO_WHITE)
            textSize = 12f
            isChecked = settings.evenPageFlip180
            setPadding(0, dp(12), 0, 0)
            setOnCheckedChangeListener { _: CompoundButton, checked: Boolean ->
                settings = settings.copy(evenPageFlip180 = checked)
                renderPreview()
            }
        }
        card.addView(flip180Switch)
        card.addView(
            makeText(
                "Use if back pages ever print upside-down on older iR3225/iR3235 firmware.",
                10.5f,
                NEO_MUTED,
            ).apply { setPadding(0, dp(2), 0, 0) }
        )
        return card
    }

    private fun buildPrintFooterBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NEO_SURFACE)
            setPadding(dp(12), dp(8), dp(12), dp(12))
        }
        printProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(8),
            ).apply { bottomMargin = dp(4) }
        }
        bar.addView(printProgressBar)
        printStatusView = makeText("", 11f, NEO_CYAN, mono = true).apply {
            visibility = View.GONE
            setPadding(0, 0, 0, dp(6))
        }
        bar.addView(printStatusView)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        printBtn = makeButton("PRINT NOW", NEO_GREEN, NEO_BLACK, NEO_BLACK) {
            startPrintJob()
        }.apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        }
        cancelBtn = makeButton("CANCEL", NEO_RED, NEO_WHITE, NEO_BLACK) {
            activeJob?.cancel()
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(48)).apply { leftMargin = dp(8) }
        }
        row.addView(printBtn)
        row.addView(cancelBtn)
        bar.addView(row)
        return bar
    }

    // ─────────────────────────── RENDERING HELPERS ───────────────────────────

    private fun renderAll() {
        renderUsbBanner(latestPrinter)
        renderBanner()
        renderFileCard()
        renderToggleStates()
        renderPreview()
        renderPrintFooter()
    }

    private fun renderUsbBanner(info: UsbPrinterInfo) {
        val (dotColor, borderColor) = when (info.status) {
            UsbConnectionStatus.CONNECTED -> NEO_GREEN to NEO_GREEN
            UsbConnectionStatus.PERMISSION_REQUIRED -> NEO_YELLOW to NEO_YELLOW
            UsbConnectionStatus.ERROR -> NEO_RED to NEO_RED
            UsbConnectionStatus.DISCONNECTED -> NEO_RED to NEO_BORDER
        }
        usbCard.background = neoCardDrawable(NEO_SURFACE, borderColor)
        usbStatusDot.setTextColor(dotColor)
        usbTitleView.text = info.displayName
        usbDetailView.text = buildString {
            append(info.detail)
            if (info.ieee1284?.commandSet != null) {
                append("\nCMD: ").append(info.ieee1284.commandSet)
            }
            if (info.status == UsbConnectionStatus.DISCONNECTED && info.allDeviceCount > 0) {
                append("\nTip: Tap DIAG to inspect or manually pick USB device.")
            }
        }

        val ps = info.portStatus
        if (ps != null && ps.hasWarning) {
            usbPortWarnView.text = "⚠ Printer status: ${ps.summary}"
            usbPortWarnView.visibility = View.VISIBLE
        } else {
            usbPortWarnView.visibility = View.GONE
        }

        allowBtn.visibility = if (info.status == UsbConnectionStatus.PERMISSION_REQUIRED) View.VISIBLE else View.GONE
        testPageBtn.isEnabled = info.status == UsbConnectionStatus.CONNECTED && !progress.isPrinting
        testPageBtn.alpha = if (testPageBtn.isEnabled) 1f else 0.5f
    }

    private fun renderBanner() {
        val msg = bannerMessage
        if (msg.isNullOrBlank()) {
            bannerCard.visibility = View.GONE
            return
        }
        bannerCard.visibility = View.VISIBLE
        bannerCard.background = neoCardDrawable(NEO_SURFACE_ALT, if (bannerIsError) NEO_RED else NEO_YELLOW)
        bannerTextView.setTextColor(if (bannerIsError) NEO_RED else NEO_WHITE)
        bannerTextView.text = msg
    }

    private fun renderFileCard() {
        convertingBar.visibility = if (isConverting) View.VISIBLE else View.GONE
        val doc = document
        fileInfoView.text = if (doc == null) {
            "No file selected. 100% offline conversion & streaming."
        } else {
            val orientTag = if (doc.firstPageWidth > doc.firstPageHeight) "Landscape" else "Portrait"
            "${doc.displayName} • ${doc.sourceExtension.uppercase(Locale.US)} • " +
                "${doc.pageCount} page(s) • $orientTag (${doc.firstPageWidth}×${doc.firstPageHeight} pt)"
        }
    }

    private fun renderToggleStates() {
        styleSegment(singleBtn, settings.sideMode == PrintSideMode.SINGLE_SIDED)
        styleSegment(duplexBtn, settings.sideMode == PrintSideMode.DOUBLE_SIDED)
        styleSegment(orientAutoBtn, settings.orientation == PageOrientation.AUTO)
        styleSegment(orientPortBtn, settings.orientation == PageOrientation.PORTRAIT)
        styleSegment(orientLandBtn, settings.orientation == PageOrientation.LANDSCAPE)
        styleSegment(ditherThreshBtn, settings.ditherMode == DitherMode.THRESHOLD)
        styleSegment(ditherFsBtn, settings.ditherMode == DitherMode.FLOYD_STEINBERG)
        copiesValueView.text = settings.copies.toString()
        flip180Switch.isEnabled = settings.sideMode == PrintSideMode.DOUBLE_SIDED
        flip180Switch.alpha = if (flip180Switch.isEnabled) 1f else 0.45f
    }

    private fun renderPreview() {
        val doc = document
        val w = doc?.firstPageWidth ?: settings.paperSize.widthPts
        val h = doc?.firstPageHeight ?: settings.paperSize.heightPts
        val plan = resolveDuplexPlan(settings.sideMode, settings.orientation, w, h, settings.evenPageFlip180)
        val totalPages = doc?.pageCount ?: 2
        val isDuplex = settings.sideMode == PrintSideMode.DOUBLE_SIDED
        val frontNum = if (isDuplex) (previewPairIndex * 2) + 1 else previewPairIndex + 1
        val backNum = if (isDuplex && frontNum + 1 <= totalPages) frontNum + 1 else null

        duplexDiagram.update(plan, frontNum, backNum, frontThumb, backThumb)
        pairLabelView.text = "Sheet ${previewPairIndex + 1}/${maxPairCount()}"
        prevPairBtn.isEnabled = previewPairIndex > 0
        nextPairBtn.isEnabled = previewPairIndex < maxPairCount() - 1
        pjlChipView.text = buildString {
            append(plan.pjlDuplexLine)
            plan.pjlBindingLine?.let { append(" • ").append(it) }
            append(" • ").append(settings.outputLanguage.pjlLanguage)
            append(" • ").append(settings.dpi).append(" DPI")
        }
    }

    private fun renderPrintFooter() {
        val printing = progress.isPrinting
        printBtn.isEnabled = !printing && !isConverting && document != null && latestPrinter.status == UsbConnectionStatus.CONNECTED
        printBtn.alpha = if (printBtn.isEnabled) 1f else 0.5f
        cancelBtn.visibility = if (printing) View.VISIBLE else View.GONE
        printProgressBar.visibility = if (printing) View.VISIBLE else View.GONE
        printProgressBar.progress = (progress.fraction * 100f).toInt()
        if (printing || progress.statusMessage.isNotBlank()) {
            printStatusView.visibility = View.VISIBLE
            val kb = progress.bytesSent / 1024L
            printStatusView.text = if (printing) "${progress.statusMessage} (${kb} KB sent)" else progress.statusMessage
        } else {
            printStatusView.visibility = View.GONE
        }
    }

    private fun maxPairCount(): Int {
        val pages = document?.pageCount ?: 2
        return if (settings.sideMode == PrintSideMode.DOUBLE_SIDED) {
            ((pages + 1) / 2).coerceAtLeast(1)
        } else {
            pages.coerceAtLeast(1)
        }
    }

    // ─────────────────────────── ACTIONS & JOBS ───────────────────────────

    private fun launchFilePicker() {
        val mimeTypes = arrayOf(
            "application/pdf",
            "application/msword",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.ms-powerpoint",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        )
        val openDoc = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
            }
        }
        val fallback = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        val chosen = if (openDoc.resolveActivity(packageManager) != null) openDoc else fallback
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(chosen, REQ_OPEN_DOCUMENT)
        } catch (e: Exception) {
            showBanner("Could not open file picker: ${e.message}", isError = true)
        }
    }

    private fun launchExportPrnPicker() {
        if (document == null) {
            showBanner("Select a document first before exporting a .PRN test file.", isError = true)
            return
        }
        val base = document?.displayName?.substringBeforeLast('.') ?: "canon_test"
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, "$base.prn")
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_EXPORT_PRN)
        } catch (e: Exception) {
            showBanner("Export .PRN requires a document provider on this device: ${e.message}", isError = true)
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_OPEN_DOCUMENT -> handleFileSelected(uri)
            REQ_EXPORT_PRN -> exportPrnToUri(uri)
        }
    }

    private fun handleFileSelected(uri: Uri) {
        isConverting = true
        bannerMessage = null
        renderAll()
        uiScope.launch {
            try {
                val doc = converter.ingest(uri, settings.paperSize) { status ->
                    uiScope.launch { fileInfoView.text = status }
                }
                document = doc
                if (doc.kitkatRawPdfFallback) {
                    settings = settings.copy(outputLanguage = OutputLanguage.RAW_PDF)
                }
                previewPairIndex = 0
                isConverting = false
                bannerMessage = doc.conversionNotice
                bannerIsError = false
                refreshPreviewThumbnails()
                renderAll()
            } catch (e: Exception) {
                isConverting = false
                showBanner(e.message ?: "Failed to load selected file.", isError = true)
            }
        }
    }

    private fun refreshPreviewThumbnails() {
        thumbJob?.cancel()
        val doc = document ?: run {
            recycleThumbs()
            return
        }
        val isDuplex = settings.sideMode == PrintSideMode.DOUBLE_SIDED
        val frontIdx = if (isDuplex) previewPairIndex * 2 else previewPairIndex
        val backIdx = if (isDuplex && frontIdx + 1 < doc.pageCount) frontIdx + 1 else -1

        thumbJob = uiScope.launch {
            val (f, b) = withContext(Dispatchers.IO) {
                val fb = PclRasterEncoder.renderPreviewThumbnail(doc.pdfFile, frontIdx, 240)
                val bb = if (backIdx >= 0) PclRasterEncoder.renderPreviewThumbnail(doc.pdfFile, backIdx, 240) else null
                fb to bb
            }
            recycleThumbs()
            frontThumb = f
            backThumb = b
            renderPreview()
        }
    }

    private fun recycleThumbs() {
        frontThumb?.let { if (!it.isRecycled) it.recycle() }
        backThumb?.let { if (!it.isRecycled) it.recycle() }
        frontThumb = null
        backThumb = null
    }

    private fun startPrintJob() {
        val doc = document ?: run {
            showBanner("Select a PDF, Word, or PowerPoint file first.", isError = true)
            return
        }
        settings = settings.copy(pageRangeInput = pageRangeInput.text.toString().trim())
        val parsed = PageRangeParser.parse(settings.pageRangeInput, doc.pageCount)
        val pageIndices = parsed.getOrElse {
            showBanner(it.message ?: "Invalid page range.", isError = true)
            return
        }

        bannerMessage = null
        progress = PrintProgress(isPrinting = true, currentPage = 0, totalPages = pageIndices.size, statusMessage = "Opening USB OTG printer...")
        renderAll()

        activeJob = uiScope.launch {
            try {
                usbManager.streamJob(
                    onBytesSent = { bytes ->
                        uiScope.launch {
                            progress = progress.copy(bytesSent = bytes)
                            renderPrintFooter()
                        }
                    },
                ) { out ->
                    PclRasterEncoder.encodePdfToStream(
                        pdfFile = doc.pdfFile,
                        pageIndices = pageIndices,
                        settings = settings,
                        jobName = doc.displayName,
                        output = out,
                    ) { cur, total, msg ->
                        uiScope.launch {
                            progress = progress.copy(currentPage = cur, totalPages = total, statusMessage = msg)
                            renderPrintFooter()
                        }
                    }
                }
                progress = progress.copy(isPrinting = false, currentPage = pageIndices.size, statusMessage = "Print job completed!")
                showBanner("Sent ${pageIndices.size} page(s) cleanly (${progress.bytesSent / 1024L} KB).", isError = false)
            } catch (_: CancellationException) {
                progress = PrintProgress(statusMessage = "Job cancelled.")
                showBanner("Print job cancelled.", isError = false)
            } catch (e: Exception) {
                progress = PrintProgress(statusMessage = "Failed.")
                showBanner(e.message ?: "Printing failed.", isError = true)
            } finally {
                activeJob = null
                renderAll()
            }
        }
    }

    private fun sendQuickTestPage() {
        val plan = resolveDuplexPlan(
            sideMode = PrintSideMode.SINGLE_SIDED,
            requestedOrientation = PageOrientation.PORTRAIT,
            pageWidth = settings.paperSize.widthPts,
            pageHeight = settings.paperSize.heightPts,
            evenPageFlip180 = false,
        )
        val deviceLabel = "${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT})"
        progress = PrintProgress(isPrinting = true, currentPage = 0, totalPages = 1, statusMessage = "Sending Quick Test Page...")
        renderPrintFooter()
        activeJob = uiScope.launch {
            try {
                val payload = PclRasterEncoder.buildQuickTestPage(
                    plan = plan,
                    paper = settings.paperSize,
                    dpi = settings.dpi,
                    language = settings.outputLanguage,
                    deviceLabel = deviceLabel,
                )
                usbManager.streamJob(
                    onBytesSent = { bytes ->
                        uiScope.launch {
                            progress = progress.copy(bytesSent = bytes)
                            renderPrintFooter()
                        }
                    },
                ) { out ->
                    out.write(payload)
                    out.flush()
                }
                progress = PrintProgress(statusMessage = "Test page sent (${payload.size} B)!")
                showBanner("Quick ${settings.outputLanguage.pjlLanguage} test page sent (${payload.size} bytes). Check the printer!", isError = false)
            } catch (_: CancellationException) {
                progress = PrintProgress(statusMessage = "Test cancelled.")
            } catch (e: Exception) {
                progress = PrintProgress(statusMessage = "Test failed.")
                showBanner(e.message ?: "Test page failed.", isError = true)
            } finally {
                activeJob = null
                renderAll()
            }
        }
    }

    private fun exportPrnToUri(uri: Uri) {
        val doc = document ?: return
        settings = settings.copy(pageRangeInput = pageRangeInput.text.toString().trim())
        val pageIndices = PageRangeParser.parse(settings.pageRangeInput, doc.pageCount).getOrElse {
            showBanner(it.message ?: "Invalid page range.", isError = true)
            return
        }
        activeJob = uiScope.launch {
            try {
                progress = PrintProgress(isPrinting = true, totalPages = pageIndices.size, statusMessage = "Exporting .PRN file...")
                renderPrintFooter()
                withContext(Dispatchers.IO) {
                    val pfd = contentResolver.openFileDescriptor(uri, "w") ?: error("Cannot open output file.")
                    pfd.use {
                        FileOutputStream(it.fileDescriptor).use { out ->
                            PclRasterEncoder.encodePdfToStream(
                                pdfFile = doc.pdfFile,
                                pageIndices = pageIndices,
                                settings = settings,
                                jobName = doc.displayName,
                                output = out,
                            ) { cur, total, msg ->
                                uiScope.launch {
                                    progress = progress.copy(currentPage = cur, totalPages = total, statusMessage = msg)
                                    renderPrintFooter()
                                }
                            }
                        }
                    }
                }
                progress = PrintProgress(statusMessage = ".PRN exported.")
                showBanner("Exported .PRN job file cleanly.", isError = false)
            } catch (e: Exception) {
                progress = PrintProgress(statusMessage = "Export failed.")
                showBanner("Export failed: ${e.message}", isError = true)
            } finally {
                activeJob = null
                renderAll()
            }
        }
    }

    // ─────────────────────────── DIALOGS ───────────────────────────

    private fun showDiagnosticsDialog() {
        diagnosticsDialog?.dismiss()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NEO_BG)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val summaryText = makeText("", 11f, NEO_WHITE, mono = true)
        val devicesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val logText = makeText("", 10f, NEO_CYAN, mono = true).apply {
            background = flatBox(NEO_SURFACE, NEO_BORDER, 1)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        btnRow.addView(
            makeButton("AUTO", NEO_SURFACE_ALT, NEO_YELLOW, NEO_YELLOW) {
                usbManager.selectDeviceManually(null)
            }.apply { layoutParams = weightBtnParams(rightMarginDp = 4); textSize = 10.5f }
        )
        btnRow.addView(
            makeButton("SOFT RESET", NEO_SURFACE_ALT, NEO_RED, NEO_RED) {
                uiScope.launch {
                    val res = usbManager.sendSoftReset()
                    Toast.makeText(
                        this@MainActivity,
                        res.getOrElse { "Reset failed: ${it.message}" },
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }.apply { layoutParams = weightBtnParams(rightMarginDp = 4); textSize = 10.5f }
        )
        btnRow.addView(
            makeButton("COPY LOG", NEO_YELLOW, NEO_BLACK, NEO_BLACK) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("CanonUsbPrintDiagnostics", usbManager.exportDiagnosticsText()))
                Toast.makeText(this@MainActivity, "Diagnostics copied!", Toast.LENGTH_SHORT).show()
            }.apply { layoutParams = weightBtnParams(rightMarginDp = 0); textSize = 10.5f }
        )

        root.addView(btnRow)
        root.addView(summaryText)
        root.addView(sectionLabel("Attached USB Devices (tap USE to force non-standard device)"))
        root.addView(devicesBox)
        root.addView(sectionLabel("OEM OTG Checklist (Why some phones don't see the copier)"))
        root.addView(
            makeText(
                "• Oppo / Realme / Vivo / OnePlus: Enable 'OTG connection' in Settings (auto-turns off after 10 min).\n" +
                    "• Xiaomi / Redmi / Samsung: Use a true OTG adapter/cable (charge-only cables won't enumerate USB).\n" +
                    "• No Canon Direct Connect app needed! This app connects directly via USB Host.\n" +
                    "• Android 4.4 KitKat (API 19): Use 'Test Page' (PCL 5e) or 'Raw PDF Direct' for .pdf files.",
                10.5f,
                NEO_MUTED,
            ).apply { setPadding(0, dp(2), 0, dp(8)) }
        )
        root.addView(sectionLabel("Live USB Event Log"))
        root.addView(logText)

        val scroll = ScrollView(this).apply { addView(root) }

        fun populate() {
            val info = latestPrinter
            summaryText.text = buildString {
                appendLine("Phone: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
                appendLine("USB Host Feature: ${if (info.hasUsbHostFeature) "YES" else "NO / MISSING"}")
                appendLine("Status: ${info.status} • Manual=${info.isManualSelection}")
                info.ieee1284?.let { appendLine("IEEE 1284: ${it.raw.take(120)}") }
                info.portStatus?.let { appendLine("Port Status: 0x${String.format(Locale.US, "%02X", it.rawByte)} (${it.summary})") }
            }
            devicesBox.removeAllViews()
            if (latestDevices.isEmpty()) {
                devicesBox.addView(
                    makeText("None detected. Check OTG adapter, cable, and copier power.", 11f, NEO_RED, mono = true)
                )
            } else {
                latestDevices.forEach { d ->
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = flatBox(NEO_SURFACE, if (d.isSelected) NEO_GREEN else NEO_BORDER, 1)
                        setPadding(dp(8), dp(6), dp(8), dp(6))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(6) }
                    }
                    val desc = makeText(
                        String.format(
                            Locale.US,
                            "%s%s\nVID:%04X PID:%04X • cls=0x%02X • perm=%s • bulkOut=%s\n%s",
                            d.displayTitle,
                            if (d.isSelected) " [ACTIVE]" else "",
                            d.vendorId,
                            d.productId,
                            d.deviceClass,
                            if (d.hasPermission) "YES" else "NO",
                            if (d.hasBulkOut) "YES" else "NO",
                            d.interfaceSummary,
                        ),
                        9.8f,
                        NEO_WHITE,
                        mono = true,
                    ).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    card.addView(desc)
                    if (d.hasBulkOut) {
                        card.addView(
                            makeButton("USE", NEO_YELLOW, NEO_BLACK, NEO_BLACK) {
                                usbManager.selectDeviceManually(d.deviceName)
                            }.apply {
                                textSize = 10f
                                setPadding(dp(8), dp(4), dp(8), dp(4))
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    dp(32),
                                ).apply { leftMargin = dp(6) }
                            }
                        )
                    }
                    devicesBox.addView(card)
                }
            }
            logText.text = if (latestLogs.isEmpty()) "(no events yet)" else latestLogs.joinToString("\n")
        }

        diagnosticsRefreshFn = { populate() }
        populate()

        diagnosticsDialog = AlertDialog.Builder(this)
            .setTitle("USB Diagnostics (Standalone v2.0.0)")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .setNeutralButton("Clear Log") { _, _ -> usbManager.clearLogs() }
            .setOnDismissListener { diagnosticsRefreshFn = null }
            .show()
    }

    private fun showSettingsDialog() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NEO_BG)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        root.addView(sectionLabel("Output Language (PDL)"))
        val langRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val langButtons = OutputLanguage.values().map { lang ->
            makeButton(
                when (lang) {
                    OutputLanguage.PCL5E -> "PCL 5e"
                    OutputLanguage.POSTSCRIPT -> "PS"
                    OutputLanguage.RAW_PDF -> "RAW PDF"
                },
                if (settings.outputLanguage == lang) NEO_YELLOW else NEO_SURFACE_ALT,
                if (settings.outputLanguage == lang) NEO_BLACK else NEO_WHITE,
                if (settings.outputLanguage == lang) NEO_BLACK else NEO_BORDER,
            ) {}
        }

        val pjlPreview = makeText("", 10f, NEO_CYAN, mono = true).apply {
            background = flatBox(NEO_SURFACE, NEO_CYAN, 1)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        fun updatePreview() {
            val w = document?.firstPageWidth ?: settings.paperSize.widthPts
            val h = document?.firstPageHeight ?: settings.paperSize.heightPts
            val plan = resolveDuplexPlan(settings.sideMode, settings.orientation, w, h, settings.evenPageFlip180)
            pjlPreview.text = String(
                PclRasterEncoder.buildPjlHeader(plan, settings.copies, settings.dpi, settings.outputLanguage),
                Charsets.US_ASCII,
            ).replace("\u001B", "<ESC>").trim()
        }

        OutputLanguage.values().forEachIndexed { idx, lang ->
            val b = langButtons[idx]
            b.layoutParams = weightBtnParams(rightMarginDp = if (idx < 2) 5 else 0)
            b.setOnClickListener {
                settings = settings.copy(outputLanguage = lang)
                OutputLanguage.values().forEachIndexed { j, l -> styleSegment(langButtons[j], l == lang) }
                updatePreview()
                renderPreview()
            }
            langRow.addView(b)
        }
        root.addView(langRow)

        root.addView(sectionLabel("Paper Size"))
        val paperRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val paperBtns = PaperSize.values().map { p -> makeButton(p.name, NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {} }
        PaperSize.values().forEachIndexed { idx, p ->
            val b = paperBtns[idx]
            styleSegment(b, settings.paperSize == p)
            b.layoutParams = weightBtnParams(rightMarginDp = if (idx == 0) 6 else 0)
            b.setOnClickListener {
                settings = settings.copy(paperSize = p)
                PaperSize.values().forEachIndexed { j, pp -> styleSegment(paperBtns[j], pp == p) }
                updatePreview()
                renderPreview()
            }
            paperRow.addView(b)
        }
        root.addView(paperRow)

        root.addView(sectionLabel("Raster Resolution (DPI)"))
        val dpis = listOf(150, 200, 300)
        val dpiRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val dpiBtns = dpis.map { d -> makeButton("$d DPI", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {} }
        dpis.forEachIndexed { idx, d ->
            val b = dpiBtns[idx]
            styleSegment(b, settings.dpi == d)
            b.layoutParams = weightBtnParams(rightMarginDp = if (idx < 2) 5 else 0)
            b.setOnClickListener {
                settings = settings.copy(dpi = d)
                dpis.forEachIndexed { j, dd -> styleSegment(dpiBtns[j], dd == d) }
                updatePreview()
                renderPreview()
            }
            dpiRow.addView(b)
        }
        root.addView(dpiRow)

        root.addView(sectionLabel("Live PJL Header Preview"))
        updatePreview()
        root.addView(pjlPreview)

        root.addView(
            makeButton("EXPORT .PRN TEST FILE", NEO_SURFACE_ALT, NEO_YELLOW, NEO_YELLOW) {
                launchExportPrnPicker()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(42),
                ).apply { topMargin = dp(12) }
            }
        )

        AlertDialog.Builder(this)
            .setTitle("Printer Settings")
            .setView(ScrollView(this).apply { addView(root) })
            .setPositiveButton("Done", null)
            .show()
    }

    // ─────────────────────────── VIEW FACTORIES ───────────────────────────

    private fun showBanner(message: String, isError: Boolean) {
        bannerMessage = message
        bannerIsError = isError
        renderAll()
    }

    private fun cardMargins(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10) }

    private fun weightBtnParams(rightMarginDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(rightMarginDp) }

    private fun neoCard(bgColor: Int, borderColor: Int): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = neoCardDrawable(bgColor, borderColor)
            setPadding(dp(12), dp(12), dp(16), dp(16))
        }

    private fun neoCardDrawable(bgColor: Int, borderColor: Int): Drawable {
        val shadow = GradientDrawable().apply { setColor(NEO_BLACK) }
        val face = GradientDrawable().apply {
            setColor(bgColor)
            setStroke(dp(2), borderColor)
        }
        val ld = LayerDrawable(arrayOf(shadow, face))
        val off = dp(4)
        ld.setLayerInset(0, off, off, 0, 0)
        ld.setLayerInset(1, 0, 0, off, off)
        return ld
    }

    private fun flatBox(bgColor: Int, borderColor: Int, strokeDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(bgColor)
            setStroke(dp(strokeDp), borderColor)
        }

    private fun styleSegment(btn: Button, selected: Boolean) {
        val bg = if (selected) NEO_YELLOW else NEO_SURFACE_ALT
        val fg = if (selected) NEO_BLACK else NEO_WHITE
        val border = if (selected) NEO_BLACK else NEO_BORDER
        btn.background = flatBox(bg, border, 2)
        btn.setTextColor(fg)
    }

    private fun makeButton(
        label: String,
        bgColor: Int,
        fgColor: Int,
        borderColor: Int,
        onClick: () -> Unit,
    ): Button = Button(this).apply {
        text = label
        setTextColor(fgColor)
        textSize = 11.5f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isAllCaps = false
        background = flatBox(bgColor, borderColor, 2)
        setPadding(dp(8), dp(4), dp(8), dp(4))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setOnClickListener { onClick() }
    }

    private fun makeText(
        content: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
        mono: Boolean = false,
    ): TextView = TextView(this).apply {
        text = content
        textSize = sizeSp
        setTextColor(color)
        typeface = Typeface.create(
            if (mono) Typeface.MONOSPACE else Typeface.DEFAULT,
            if (bold) Typeface.BOLD else Typeface.NORMAL,
        )
    }

    private fun sectionLabel(text: String): TextView =
        makeText(text, 10.5f, NEO_MUTED, bold = true, mono = true).apply {
            setPadding(0, dp(10), 0, dp(4))
        }
}
