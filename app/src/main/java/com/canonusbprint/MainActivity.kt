package com.canonusbprint

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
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
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.canonusbprint.convert.OfficeToPdfConverter
import com.canonusbprint.data.DitherMode
import com.canonusbprint.data.FlipDirection
import com.canonusbprint.data.LoadedDocument
import com.canonusbprint.data.OutputLanguage
import com.canonusbprint.data.PageOrientation
import com.canonusbprint.data.PaperSize
import com.canonusbprint.data.PrintJobSettings
import com.canonusbprint.data.PrintProgress
import com.canonusbprint.data.PrintSideMode
import com.canonusbprint.data.ResolvedDuplexPlan
import com.canonusbprint.data.SheetPreview
import com.canonusbprint.data.UsbConnectionStatus
import com.canonusbprint.data.UsbDeviceSnapshot
import com.canonusbprint.data.UsbPrinterInfo
import com.canonusbprint.data.buildSheetList
import com.canonusbprint.data.resolveDuplexPlan
import com.canonusbprint.pdl.PageRangeParser
import com.canonusbprint.pdl.PclRasterEncoder
import com.canonusbprint.ui.FlipSheetView
import com.canonusbprint.update.AppUpdater
import com.canonusbprint.update.UpdateCheckResult
import com.canonusbprint.update.UpdateVersionHelper
import com.canonusbprint.usb.UsbPrinterManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.util.Locale

/**
 * Pure programmatic Android Activity (API 19 Android 4.4 KitKat -> API 35/36 Android 15/16).
 * v2.1.0 adds:
 *  - Three-option Sides selector: SINGLE-SIDED | DOUBLE-SIDED | CUSTOM
 *  - CUSTOM mode showing ALL physical sheets below with interactive swipe/tap 3D flip,
 *    Horizontal (Book) vs Vertical (Calendar) flip axis toggle, and per-page 180° flip override
 *  - Auto-play stack/flip preview animation (Single: slide off; Duplex: flip then slide off)
 *  - Live on-screen Print Visualizer animating the actual sheets while streaming to the printer
 *  - Android Share Sheet (ACTION_SEND) & Open With (ACTION_VIEW) for WhatsApp, Google Drive, etc.
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_OPEN_DOCUMENT = 1001
        private const val REQ_EXPORT_PRN = 1002
        private const val MAX_CUSTOM_THUMBS = 32
        private const val MAX_CUSTOM_SHEET_CARDS = 60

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
    private lateinit var updater: AppUpdater
    private var availableRelease: UpdateVersionHelper.ReleaseInfo? = null
    private var lastUpdateStatusText: String = "Tap Check Updates to query GitHub Releases."
    private var isCheckingUpdate = false
    private var isDownloadingUpdate = false
    private var updateJob: Job? = null

    private var document: LoadedDocument? = null
    private var settings = PrintJobSettings()
    private var progress = PrintProgress()
    private var previewSheetIndex = 0
    private var bannerMessage: String? = null
    private var bannerIsError = false
    private var isConverting = false
    private var activeJob: Job? = null
    private var previewAnimJob: Job? = null
    private var thumbJob: Job? = null
    private var showAllCustomSheets = false

    // Bounded RGB_565 thumbnail cache keyed by 0-based PDF page index (safe for low-RAM KitKat phones)
    private val thumbCache = LinkedHashMap<Int, Bitmap>()
    // Active razor-sharp ARGB_8888 thumbnails for the large main Flip Preview (max 2 bitmaps at a time)
    private var activeHiResFrontIdx = -1
    private var activeHiResFrontBmp: Bitmap? = null
    private var activeHiResBackIdx = -1
    private var activeHiResBackBmp: Bitmap? = null
    private var hiResThumbJob: Job? = null
    private val customSheetViews = ArrayList<FlipSheetView>()
    private val customSheetPairs = ArrayList<SheetPreview>()

    private var latestPrinter = UsbPrinterInfo()
    private var latestDevices: List<UsbDeviceSnapshot> = emptyList()
    private var latestLogs: List<String> = emptyList()
    private var diagnosticsDialog: AlertDialog? = null
    private var diagnosticsRefreshFn: (() -> Unit)? = null

    // Live print visualizer dialog state
    private var livePrintDialog: AlertDialog? = null
    private var livePrintSheetView: FlipSheetView? = null
    private var livePrintPhaseView: TextView? = null
    private var livePrintMetaView: TextView? = null
    private var livePrintProgressBar: ProgressBar? = null
    private var livePrintActionBtn: Button? = null
    private var livePrintLastSheetIdx = -1
    private var livePrintCurrentPlan: ResolvedDuplexPlan? = null
    private var livePrintTotalPages = 0
    private var livePrintTotalSheets = 0
    private var livePrintJobPageIndices: List<Int> = emptyList()

    // Dynamic UI references
    private lateinit var headerUsbStatusView: TextView
    private lateinit var usbCard: LinearLayout
    private lateinit var settingsHeaderBtn: ImageButton
    private lateinit var updateBannerCard: LinearLayout
    private lateinit var updateBannerTextView: TextView
    private lateinit var updateBannerProg: ProgressBar
    private lateinit var updateBannerInstallBtn: Button
    private lateinit var usbStatusDot: TextView
    private lateinit var usbTitleView: TextView
    private lateinit var usbDetailView: TextView
    private lateinit var usbPortWarnView: TextView
    private lateinit var allowBtn: Button
    private lateinit var testPageBtn: Button
    private lateinit var loadedFileBar: LinearLayout
    private lateinit var loadedFileTitleView: TextView
    private lateinit var loadedFileMetaView: TextView
    private lateinit var bannerCard: LinearLayout
    private lateinit var bannerTextView: TextView
    private lateinit var fileCard: LinearLayout
    private lateinit var fileInfoView: TextView
    private lateinit var convertingBar: ProgressBar
    private lateinit var flipSheetPreview: FlipSheetView
    private lateinit var pairLabelView: TextView
    private lateinit var prevPairBtn: Button
    private lateinit var nextPairBtn: Button
    private lateinit var flipNowBtn: Button
    private lateinit var animateAllBtn: Button
    private lateinit var pjlChipView: TextView
    private lateinit var singleBtn: Button
    private lateinit var duplexBtn: Button
    private lateinit var customBtn: Button
    private lateinit var customPanel: LinearLayout
    private lateinit var customDuplexBtn: Button
    private lateinit var customSingleBtn: Button
    private lateinit var customHorizBtn: Button
    private lateinit var customVertBtn: Button
    private lateinit var customSummaryView: TextView
    private lateinit var customSheetsContainer: LinearLayout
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
        updater = AppUpdater(applicationContext)

        setContentView(buildRootView())
        usbManager.register()
        handleIncomingIntent(intent)

        // Automatically remove leftover update APKs & stale temp files on launch (especially post-update!)
        uiScope.launch {
            val report = updater.cleanupAfterLaunch()
            if (report.wasPostUpdateCleanup) {
                val freed = if (report.deletedBytes > 0L) " (${UpdateVersionHelper.formatBytes(report.deletedBytes)} freed)" else ""
                showBanner(
                    "Updated from ${report.updatedFromVersionName} to v${BuildConfig.VERSION_NAME}! Temporary update APK cleaned from cache$freed.",
                    isError = false,
                )
            }
            checkForUpdatesQuietly()
        }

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
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        previewAnimJob?.cancel()
        updateJob?.cancel()
        activeJob?.cancel()
        thumbJob?.cancel()
        hiResThumbJob?.cancel()
        recycleHiResThumbs()
        recycleThumbCache()
        diagnosticsDialog?.dismiss()
        livePrintDialog?.dismiss()
        usbManager.close()
        uiScope.cancel()
        super.onDestroy()
    }

    /** Handles USB attach intents plus Android Share (ACTION_SEND) and Open With (ACTION_VIEW). */
    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                usbManager.handleIntent(intent)
            }
            Intent.ACTION_SEND -> {
                val uri = extractSharedUri(intent)
                if (uri != null) {
                    // Clear action so resuming/rotating won't re-ingest the same shared file
                    setIntent(Intent(Intent.ACTION_MAIN))
                    handleFileSelected(uri, sourceTag = "Shared")
                } else {
                    showBanner("Received share intent without a readable file URI.", isError = true)
                }
            }
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: extractClipUri(intent)
                if (uri != null) {
                    setIntent(Intent(Intent.ACTION_MAIN))
                    handleFileSelected(uri, sourceTag = "Opened")
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractSharedUri(intent: Intent): Uri? {
        val streamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        return streamUri ?: extractClipUri(intent) ?: intent.data
    }

    private fun extractClipUri(intent: Intent): Uri? =
        intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri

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

        outer.addView(buildHeaderBar())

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
        content.addView(buildUpdateBannerCard(), cardMargins())
        content.addView(buildLoadedFileBar(), cardMargins())
        content.addView(buildAlertBannerCard(), cardMargins())
        content.addView(buildFileCard(), cardMargins())
        content.addView(buildPreviewCard(), cardMargins())
        content.addView(buildControlsCard(), cardMargins())

        scroll.addView(content)
        outer.addView(scroll)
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
            titleRow.addView(makeText("CANON USB PRINT", 16f, NEO_WHITE, bold = true))
            titleRow.addView(
                makeText(" v${BuildConfig.VERSION_NAME} ", 10f, NEO_BLACK, bold = true, mono = true).apply {
                    background = flatBox(NEO_YELLOW, NEO_BLACK, 1)
                    setPadding(dp(4), dp(1), dp(4), dp(1))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { leftMargin = dp(8) }
                }
            )
            titleCol.addView(titleRow)
            headerUsbStatusView = makeText("● Not Connected", 11f, NEO_RED, bold = true, mono = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
                setOnClickListener { showDiagnosticsDialog() }
            }
            titleCol.addView(headerUsbStatusView)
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
            settingsHeaderBtn = ImageButton(context).apply {
                contentDescription = "Settings"
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                background = flatBox(NEO_SURFACE_ALT, NEO_BORDER, 2)
                setImageDrawable(GearIconDrawable(NEO_WHITE))
                setPadding(dp(7), dp(7), dp(7), dp(7))
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(36))
                setOnClickListener { showSettingsDialog() }
            }
            addView(settingsHeaderBtn)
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

    /** Dedicated top update banner with a direct green INSTALL button and NO dismiss cross. */
    private fun buildUpdateBannerCard(): View {
        updateBannerCard = neoCard(NEO_SURFACE_ALT, NEO_GREEN).apply {
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(14), dp(12))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        updateBannerTextView = makeText("", 11.5f, NEO_WHITE, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(updateBannerTextView)
        updateBannerInstallBtn = makeButton("INSTALL", NEO_GREEN, NEO_BLACK, NEO_BLACK) {
            val rel = availableRelease ?: return@makeButton
            startDirectUpdateInstall(
                release = rel,
                onStatus = { msg, color ->
                    updateBannerTextView.setTextColor(color)
                    updateBannerTextView.text = msg
                },
                onProgress = { pct, visible ->
                    updateBannerProg.visibility = if (visible) View.VISIBLE else View.GONE
                    updateBannerProg.progress = pct
                },
                onBusyChanged = { busy ->
                    updateBannerInstallBtn.isEnabled = !busy
                    updateBannerInstallBtn.alpha = if (busy) 0.55f else 1f
                    updateBannerInstallBtn.text = if (busy) "..." else "INSTALL"
                },
            )
        }.apply {
            textSize = 11f
            setPadding(dp(12), dp(4), dp(12), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(36),
            ).apply { leftMargin = dp(8) }
        }
        row.addView(updateBannerInstallBtn)
        updateBannerCard.addView(row)

        updateBannerProg = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(7),
            ).apply { topMargin = dp(6) }
        }
        updateBannerCard.addView(updateBannerProg)
        return updateBannerCard
    }

    /** Compact yellowish bar shown at the top once a file is loaded (replaces the big Select File card). */
    private fun buildLoadedFileBar(): View {
        loadedFileBar = neoCard(NEO_SURFACE_ALT, NEO_YELLOW).apply {
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(14), dp(12))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        loadedFileTitleView = makeText("", 12.5f, NEO_WHITE, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        loadedFileMetaView = makeText("", 10f, NEO_YELLOW, mono = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(loadedFileTitleView)
        textCol.addView(loadedFileMetaView)
        row.addView(textCol)

        row.addView(
            makeButton("SELECT", NEO_YELLOW, NEO_BLACK, NEO_BLACK) {
                launchFilePicker()
            }.apply {
                textSize = 10.5f
                setPadding(dp(10), dp(4), dp(10), dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(34),
                ).apply { leftMargin = dp(8) }
            }
        )
        row.addView(
            makeButton("×", NEO_SURFACE, NEO_WHITE, NEO_BORDER) {
                clearLoadedDocument()
            }.apply {
                textSize = 15f
                setPadding(dp(8), dp(2), dp(8), dp(2))
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { leftMargin = dp(6) }
            }
        )
        loadedFileBar.addView(row)
        return loadedFileBar
    }

    private fun buildFileCard(): View {
        fileCard = neoCard(NEO_SURFACE, NEO_BORDER)
        fileCard.addView(makeText("1. DOCUMENT (OR SHARE FROM WHATSAPP / DRIVE)", 10.5f, NEO_YELLOW, bold = true, mono = true))
        fileCard.addView(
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
        fileCard.addView(convertingBar)
        fileInfoView = makeText("No file selected. Tap above or Share any PDF/Word/PPT to Canon USB Print.", 11.5f, NEO_MUTED, mono = true).apply {
            setPadding(0, dp(8), 0, 0)
        }
        fileCard.addView(fileInfoView)
        return fileCard
    }

    private fun buildPreviewCard(): View {
        val card = neoCard(NEO_SURFACE, NEO_BORDER)
        val hdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hdr.addView(
            makeText("2. INTERACTIVE FLIP PREVIEW", 10.5f, NEO_YELLOW, bold = true, mono = true).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        prevPairBtn = makeButton("◀", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {
            navigatePreviewSheet(forward = false)
        }.apply {
            setPadding(dp(8), dp(2), dp(8), dp(2))
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(30)).apply { rightMargin = dp(4) }
        }
        pairLabelView = makeText("Sheet 1/1", 10.5f, NEO_MUTED, mono = true).apply {
            setPadding(dp(4), 0, dp(4), 0)
        }
        nextPairBtn = makeButton("▶", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {
            navigatePreviewSheet(forward = true)
        }.apply {
            setPadding(dp(8), dp(2), dp(8), dp(2))
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(30)).apply { leftMargin = dp(4) }
        }
        hdr.addView(prevPairBtn)
        hdr.addView(pairLabelView)
        hdr.addView(nextPairBtn)
        card.addView(hdr)

        flipSheetPreview = FlipSheetView(this).apply {
            customDesiredHeightDp = 380f
            enableSheetSwipe = true
            onNextSheetListener = { navigatePreviewSheet(forward = true) }
            onPrevSheetListener = { navigatePreviewSheet(forward = false) }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
        }
        card.addView(flipSheetPreview)

        val previewActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
        }
        flipNowBtn = makeButton("FLIP SHEET", NEO_SURFACE_ALT, NEO_CYAN, NEO_CYAN) {
            stopPreviewAnimation()
            flipSheetPreview.toggleFlipAnimated()
        }.apply {
            layoutParams = weightBtnParams(rightMarginDp = 6)
            textSize = 11f
        }
        animateAllBtn = makeButton("▶ ANIMATE ALL", NEO_SURFACE_ALT, NEO_GREEN, NEO_GREEN) {
            if (previewAnimJob != null) {
                stopPreviewAnimation()
            } else {
                startPreviewAnimation()
            }
        }.apply {
            layoutParams = weightBtnParams(rightMarginDp = 0)
            textSize = 11f
        }
        previewActions.addView(flipNowBtn)
        previewActions.addView(animateAllBtn)
        card.addView(previewActions)

        pjlChipView = makeText("", 10.5f, NEO_CYAN, bold = true, mono = true).apply {
            background = flatBox(NEO_BG, NEO_CYAN, 1)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        card.addView(pjlChipView)
        return card
    }

    private fun buildControlsCard(): View {
        val card = neoCard(NEO_SURFACE, NEO_BORDER)
        card.addView(makeText("3. PRINT & DUPLEX CONTROLS", 11f, NEO_YELLOW, bold = true, mono = true))

        // Three-option Sides selector: SINGLE-SIDED | DOUBLE-SIDED | CUSTOM
        card.addView(sectionLabel("Sides"))
        val sideRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        singleBtn = makeButton("SINGLE", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {
            stopPreviewAnimation()
            settings = settings.copy(sideMode = PrintSideMode.SINGLE_SIDED)
            previewSheetIndex = 0
            renderAll()
        }.apply { layoutParams = weightBtnParams(rightMarginDp = 5) }
        duplexBtn = makeButton("DOUBLE", NEO_YELLOW, NEO_BLACK, NEO_BLACK) {
            stopPreviewAnimation()
            settings = settings.copy(sideMode = PrintSideMode.DOUBLE_SIDED)
            previewSheetIndex = 0
            renderAll()
        }.apply { layoutParams = weightBtnParams(rightMarginDp = 5) }
        customBtn = makeButton("CUSTOM", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {
            stopPreviewAnimation()
            settings = settings.copy(sideMode = PrintSideMode.CUSTOM)
            previewSheetIndex = 0
            renderAll()
        }.apply { layoutParams = weightBtnParams(rightMarginDp = 0) }
        sideRow.addView(singleBtn)
        sideRow.addView(duplexBtn)
        sideRow.addView(customBtn)
        card.addView(sideRow)

        // Orientation
        card.addView(sectionLabel("Orientation (Auto sets Book Flip binding cleanly)"))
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
                if (settings.sideMode == PrintSideMode.CUSTOM) rebuildCustomSheetsList()
            }
        }
        card.addView(flip180Switch)
        card.addView(
            makeText(
                "Use if back pages print upside-down on older iR3225/iR3235 firmware.",
                10.5f,
                NEO_MUTED,
            ).apply { setPadding(0, dp(2), 0, 0) }
        )

        // Dedicated CUSTOM Mode Panel showing ALL pages below with swipe-to-flip & axis toggle
        customPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = flatBox(NEO_BG, NEO_CYAN, 2)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        }
        customPanel.addView(makeText("CUSTOM ALL-PAGES FLIP STUDIO", 11f, NEO_CYAN, bold = true, mono = true))
        customPanel.addView(
            makeText(
                "Swipe or tap any sheet below to flip Front ↔ Back. Change flip axis or rotate individual pages 180° to verify every sheet before printing.",
                10.5f,
                NEO_MUTED,
            ).apply { setPadding(0, dp(2), 0, dp(6)) }
        )

        val customLayoutRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        customDuplexBtn = makeButton("DUPLEX SHEETS", NEO_YELLOW, NEO_BLACK, NEO_BLACK) {
            settings = settings.copy(customDuplex = true)
            previewSheetIndex = 0
            renderAll()
        }.apply { layoutParams = weightBtnParams(rightMarginDp = 6); textSize = 10.5f }
        customSingleBtn = makeButton("SINGLE SHEETS", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {
            settings = settings.copy(customDuplex = false)
            previewSheetIndex = 0
            renderAll()
        }.apply { layoutParams = weightBtnParams(rightMarginDp = 0); textSize = 10.5f }
        customLayoutRow.addView(customDuplexBtn)
        customLayoutRow.addView(customSingleBtn)
        customPanel.addView(customLayoutRow)

        customPanel.addView(sectionLabel("Flip Direction (updates 3D flip axis & PJL binding live)"))
        val axisRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        customHorizBtn = makeButton("⇄ HORIZONTAL (BOOK)", NEO_YELLOW, NEO_BLACK, NEO_BLACK) {
            settings = settings.copy(customFlipDirection = FlipDirection.HORIZONTAL)
            renderAll()
        }.apply { layoutParams = weightBtnParams(rightMarginDp = 6); textSize = 10.5f }
        customVertBtn = makeButton("⇅ VERTICAL (CALENDAR)", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {
            settings = settings.copy(customFlipDirection = FlipDirection.VERTICAL)
            renderAll()
        }.apply { layoutParams = weightBtnParams(rightMarginDp = 0); textSize = 10.5f }
        axisRow.addView(customHorizBtn)
        axisRow.addView(customVertBtn)
        customPanel.addView(axisRow)

        customSummaryView = makeText("", 10.5f, NEO_GREEN, mono = true).apply {
            setPadding(0, dp(8), 0, dp(6))
        }
        customPanel.addView(customSummaryView)

        customSheetsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        customPanel.addView(customSheetsContainer)

        card.addView(customPanel)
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

    private fun currentPlan(): ResolvedDuplexPlan {
        val doc = document
        val w = doc?.firstPageWidth ?: settings.paperSize.widthPts
        val h = doc?.firstPageHeight ?: settings.paperSize.heightPts
        return resolveDuplexPlan(
            sideMode = settings.sideMode,
            requestedOrientation = settings.orientation,
            pageWidth = w,
            pageHeight = h,
            evenPageFlip180 = settings.evenPageFlip180,
            customDuplex = settings.customDuplex,
            customFlipDirection = settings.customFlipDirection,
        )
    }

    private fun currentSheetList(): List<SheetPreview> {
        val pages = document?.pageCount ?: 4
        return buildSheetList(pages, settings.isEffectiveDuplex)
    }

    private fun renderAll() {
        renderUsbBanner(latestPrinter)
        renderBanner()
        renderFileCard()
        renderToggleStates()
        renderPreview()
        renderCustomPanel()
        renderPrintFooter()
    }

    private fun renderUsbBanner(info: UsbPrinterInfo) {
        val (dotColor, statusText) = when (info.status) {
            UsbConnectionStatus.CONNECTED -> NEO_GREEN to "● Connected"
            UsbConnectionStatus.PERMISSION_REQUIRED -> NEO_YELLOW to "● Tap ALLOW USB"
            UsbConnectionStatus.ERROR -> NEO_RED to "● USB Error"
            UsbConnectionStatus.DISCONNECTED -> NEO_RED to "● Not Connected"
        }
        if (::headerUsbStatusView.isInitialized) {
            headerUsbStatusView.setTextColor(dotColor)
            headerUsbStatusView.text = statusText
        }

        // Hide the entire Disconnected / OTG-check card when unplugged to keep the workspace clean!
        if (info.status == UsbConnectionStatus.DISCONNECTED) {
            usbCard.visibility = View.GONE
            testPageBtn.isEnabled = false
            return
        }

        usbCard.visibility = View.VISIBLE
        val borderColor = when (info.status) {
            UsbConnectionStatus.CONNECTED -> NEO_GREEN
            UsbConnectionStatus.PERMISSION_REQUIRED -> NEO_YELLOW
            else -> NEO_RED
        }
        usbCard.background = neoCardDrawable(NEO_SURFACE, borderColor)
        usbStatusDot.setTextColor(dotColor)
        usbTitleView.text = info.displayName
        usbDetailView.text = buildString {
            append(info.detail)
            if (info.ieee1284?.commandSet != null) {
                append("\nCMD: ").append(info.ieee1284.commandSet)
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
        val doc = document
        if (doc == null || isConverting) {
            // Show Select File card only when no file is loaded (or while converting)
            fileCard.visibility = View.VISIBLE
            loadedFileBar.visibility = View.GONE
            convertingBar.visibility = if (isConverting) View.VISIBLE else View.GONE
            if (!isConverting) {
                fileInfoView.text = "No file selected. Tap above or Share any PDF/Word/PPT to Canon USB Print."
            }
        } else {
            // Collapse the big Select File card completely & show compact yellowish top bar w/ SELECT + X
            fileCard.visibility = View.GONE
            loadedFileBar.visibility = View.VISIBLE
            val orientTag = if (doc.firstPageWidth > doc.firstPageHeight) "Landscape" else "Portrait"
            loadedFileTitleView.text = doc.displayName
            loadedFileMetaView.text = "${doc.sourceExtension.uppercase(Locale.US)} • ${doc.pageCount} page(s) • $orientTag"
        }
    }

    private fun clearLoadedDocument() {
        stopPreviewAnimation()
        thumbJob?.cancel()
        hiResThumbJob?.cancel()
        recycleHiResThumbs()
        recycleThumbCache()
        document = null
        previewSheetIndex = 0
        showAllCustomSheets = false
        settings = settings.copy(customRotatedPages180 = emptySet())
        bannerMessage = null
        renderAll()
    }

    private fun navigatePreviewSheet(forward: Boolean) {
        stopPreviewAnimation()
        val sheets = currentSheetList()
        if (sheets.isEmpty()) return
        val nextIdx = if (forward) previewSheetIndex + 1 else previewSheetIndex - 1
        if (nextIdx !in sheets.indices) return
        previewSheetIndex = nextIdx
        val targetSheet = sheets[nextIdx]
        val plan = currentPlan()
        val frontRot = settings.shouldRotatePage180(targetSheet.frontPageIndex, targetSheet.frontPageIndex, plan)
        val backRot = targetSheet.backPageIndex?.let { settings.shouldRotatePage180(it, it, plan) } ?: false

        flipSheetPreview.animateSheetOutAndSwap(
            swapContent = {
                val fBmp = if (activeHiResFrontIdx == targetSheet.frontPageIndex) activeHiResFrontBmp else thumbCache[targetSheet.frontPageIndex]
                val bBmp = targetSheet.backPageIndex?.let { bi ->
                    if (activeHiResBackIdx == bi) activeHiResBackBmp else thumbCache[bi]
                }
                flipSheetPreview.bind(
                    frontLabel = if (targetSheet.isDuplex) "FRONT • P${targetSheet.frontPageIndex + 1}" else "PAGE ${targetSheet.frontPageIndex + 1}",
                    backLabel = targetSheet.backPageIndex?.let { "BACK • P${it + 1}" } ?: "BLANK",
                    frontThumb = fBmp,
                    backThumb = bBmp,
                    hasBackPage = targetSheet.backPageIndex != null,
                    isDuplexSheet = targetSheet.isDuplex,
                    orientation = plan.orientation,
                    flipDirection = plan.flipDirection,
                    frontRotate180 = frontRot,
                    backRotate180 = backRot,
                    showBack = false,
                    canGoPrev = nextIdx > 0,
                    canGoNext = nextIdx < sheets.size - 1,
                )
                pairLabelView.text = "Sheet ${targetSheet.sheetNumber}/${sheets.size}"
                prevPairBtn.isEnabled = nextIdx > 0
                nextPairBtn.isEnabled = nextIdx < sheets.size - 1
                loadActiveHighResThumbs(targetSheet)
            },
            forward = forward,
        )
    }

    private fun renderToggleStates() {
        styleSegment(singleBtn, settings.sideMode == PrintSideMode.SINGLE_SIDED)
        styleSegment(duplexBtn, settings.sideMode == PrintSideMode.DOUBLE_SIDED)
        styleSegment(customBtn, settings.sideMode == PrintSideMode.CUSTOM)
        styleSegment(orientAutoBtn, settings.orientation == PageOrientation.AUTO)
        styleSegment(orientPortBtn, settings.orientation == PageOrientation.PORTRAIT)
        styleSegment(orientLandBtn, settings.orientation == PageOrientation.LANDSCAPE)
        styleSegment(ditherThreshBtn, settings.ditherMode == DitherMode.THRESHOLD)
        styleSegment(ditherFsBtn, settings.ditherMode == DitherMode.FLOYD_STEINBERG)
        styleSegment(customDuplexBtn, settings.customDuplex)
        styleSegment(customSingleBtn, !settings.customDuplex)
        styleSegment(customHorizBtn, settings.customFlipDirection == FlipDirection.HORIZONTAL)
        styleSegment(customVertBtn, settings.customFlipDirection == FlipDirection.VERTICAL)
        copiesValueView.text = settings.copies.toString()
        flip180Switch.isEnabled = settings.isEffectiveDuplex
        flip180Switch.alpha = if (flip180Switch.isEnabled) 1f else 0.45f
    }

    private fun renderPreview() {
        val plan = currentPlan()
        val sheets = currentSheetList()
        if (previewSheetIndex >= sheets.size) previewSheetIndex = (sheets.size - 1).coerceAtLeast(0)
        val sheet = sheets.getOrNull(previewSheetIndex)
            ?: SheetPreview(1, 0, if (settings.isEffectiveDuplex) 1 else null, settings.isEffectiveDuplex)

        val frontRot = settings.shouldRotatePage180(sheet.frontPageIndex, sheet.frontPageIndex, plan)
        val backRot = sheet.backPageIndex?.let { settings.shouldRotatePage180(it, it, plan) } ?: false
        val frontBmp = if (activeHiResFrontIdx == sheet.frontPageIndex && activeHiResFrontBmp != null) {
            activeHiResFrontBmp
        } else {
            thumbCache[sheet.frontPageIndex]
        }
        val backBmp = sheet.backPageIndex?.let { bi ->
            if (activeHiResBackIdx == bi && activeHiResBackBmp != null) activeHiResBackBmp else thumbCache[bi]
        }

        flipSheetPreview.bind(
            frontLabel = if (sheet.isDuplex) "FRONT • P${sheet.frontPageIndex + 1}" else "PAGE ${sheet.frontPageIndex + 1}",
            backLabel = sheet.backPageIndex?.let { "BACK • P${it + 1}" } ?: "BLANK",
            frontThumb = frontBmp,
            backThumb = backBmp,
            hasBackPage = sheet.backPageIndex != null,
            isDuplexSheet = sheet.isDuplex,
            orientation = plan.orientation,
            flipDirection = plan.flipDirection,
            frontRotate180 = frontRot,
            backRotate180 = backRot,
            showBack = false,
            canGoPrev = previewSheetIndex > 0,
            canGoNext = previewSheetIndex < sheets.size - 1,
        )

        if (document != null && (activeHiResFrontIdx != sheet.frontPageIndex || activeHiResBackIdx != (sheet.backPageIndex ?: -1))) {
            loadActiveHighResThumbs(sheet)
        }

        pairLabelView.text = "Sheet ${sheet.sheetNumber}/${sheets.size.coerceAtLeast(1)}"
        prevPairBtn.isEnabled = previewSheetIndex > 0
        nextPairBtn.isEnabled = previewSheetIndex < sheets.size - 1
        flipNowBtn.isEnabled = sheet.isDuplex
        flipNowBtn.alpha = if (sheet.isDuplex) 1f else 0.4f
        flipNowBtn.text = if (plan.flipDirection == FlipDirection.VERTICAL) "⇅ FLIP SHEET" else "⇄ FLIP SHEET"
        animateAllBtn.text = if (previewAnimJob != null) "■ STOP" else "▶ ANIMATE ALL"

        pjlChipView.text = buildString {
            append(plan.pjlDuplexLine)
            plan.pjlBindingLine?.let { append(" • ").append(it) }
            if (sheet.isDuplex) append(" • ").append(plan.flipDirection.shortLabel)
            append(" • ").append(settings.outputLanguage.pjlLanguage)
            append(" • ").append(settings.dpi).append(" DPI")
        }
    }

    private fun renderCustomPanel() {
        val visible = settings.sideMode == PrintSideMode.CUSTOM
        customPanel.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        rebuildCustomSheetsList()
    }

    private fun rebuildCustomSheetsList() {
        customSheetsContainer.removeAllViews()
        customSheetViews.clear()
        customSheetPairs.clear()

        val doc = document
        if (doc == null) {
            customSummaryView.text = "Select or share a PDF/Word/PPT above to inspect & flip all sheets here."
            return
        }

        val plan = currentPlan()
        val sheets = buildSheetList(doc.pageCount, settings.customDuplex)
        val displayCount = if (showAllCustomSheets) sheets.size else minOf(sheets.size, MAX_CUSTOM_SHEET_CARDS)
        val customRotCount = settings.customRotatedPages180.size

        customSummaryView.text = buildString {
            append("ALL ${sheets.size} SHEET(S) • ${doc.pageCount} PAGE(S) • ")
            append(if (plan.binding != null) plan.flipDirection.shortLabel + " (" + plan.binding.pjlValue + ")" else "DUPLEX=OFF")
            if (customRotCount > 0) append(" • $customRotCount rotated 180°")
        }

        for (i in 0 until displayCount) {
            val sheet = sheets[i]
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = flatBox(NEO_SURFACE, NEO_BORDER, 2)
                setPadding(dp(10), dp(8), dp(10), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) }
            }

            val backStr = sheet.backPageIndex?.let { " + BACK P${it + 1}" } ?: if (sheet.isDuplex) " + BLANK" else ""
            val titleTxt = if (sheet.isDuplex) {
                "SHEET ${sheet.sheetNumber} • FRONT P${sheet.frontPageIndex + 1}$backStr"
            } else {
                "SHEET ${sheet.sheetNumber} • PAGE ${sheet.frontPageIndex + 1} (SINGLE)"
            }
            card.addView(makeText(titleTxt, 10.5f, NEO_YELLOW, bold = true, mono = true))

            val frontRot = settings.shouldRotatePage180(sheet.frontPageIndex, sheet.frontPageIndex, plan)
            val backRot = sheet.backPageIndex?.let { settings.shouldRotatePage180(it, it, plan) } ?: false

            val sv = FlipSheetView(this).apply {
                customDesiredHeightDp = 290f
                enableSheetSwipe = false
                bind(
                    frontLabel = if (sheet.isDuplex) "FRONT • P${sheet.frontPageIndex + 1}" else "PAGE ${sheet.frontPageIndex + 1}",
                    backLabel = sheet.backPageIndex?.let { "BACK • P${it + 1}" } ?: "BLANK",
                    frontThumb = thumbCache[sheet.frontPageIndex],
                    backThumb = sheet.backPageIndex?.let { thumbCache[it] },
                    hasBackPage = sheet.backPageIndex != null,
                    isDuplexSheet = sheet.isDuplex,
                    orientation = plan.orientation,
                    flipDirection = plan.flipDirection,
                    frontRotate180 = frontRot,
                    backRotate180 = backRot,
                    showBack = false,
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(4) }
            }
            customSheetViews.add(sv)
            customSheetPairs.add(sheet)
            card.addView(sv)

            val controls = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(6) }
            }
            if (sheet.isDuplex) {
                controls.addView(
                    makeButton(
                        if (plan.flipDirection == FlipDirection.VERTICAL) "⇅ FLIP" else "⇄ FLIP",
                        NEO_SURFACE_ALT,
                        NEO_CYAN,
                        NEO_CYAN,
                    ) { sv.toggleFlipAnimated() }.apply {
                        layoutParams = weightBtnParams(rightMarginDp = 4)
                        textSize = 10f
                    }
                )
            }
            val frontActive = settings.customRotatedPages180.contains(sheet.frontPageIndex)
            controls.addView(
                makeButton(
                    if (frontActive) "↻ F 180° ON" else "↻ F 180°",
                    if (frontActive) NEO_YELLOW else NEO_SURFACE_ALT,
                    if (frontActive) NEO_BLACK else NEO_WHITE,
                    if (frontActive) NEO_BLACK else NEO_BORDER,
                ) {
                    toggleCustomPage180(sheet.frontPageIndex)
                }.apply {
                    layoutParams = weightBtnParams(rightMarginDp = if (sheet.backPageIndex != null) 4 else 0)
                    textSize = 10f
                }
            )
            sheet.backPageIndex?.let { backIdx ->
                val backActive = settings.customRotatedPages180.contains(backIdx)
                controls.addView(
                    makeButton(
                        if (backActive) "↻ B 180° ON" else "↻ B 180°",
                        if (backActive) NEO_YELLOW else NEO_SURFACE_ALT,
                        if (backActive) NEO_BLACK else NEO_WHITE,
                        if (backActive) NEO_BLACK else NEO_BORDER,
                    ) {
                        toggleCustomPage180(backIdx)
                    }.apply {
                        layoutParams = weightBtnParams(rightMarginDp = 0)
                        textSize = 10f
                    }
                )
            }
            card.addView(controls)
            customSheetsContainer.addView(card)
        }

        if (sheets.size > displayCount) {
            customSheetsContainer.addView(
                makeButton(
                    "SHOW ALL ${sheets.size} SHEETS (+${sheets.size - displayCount} more)",
                    NEO_SURFACE_ALT,
                    NEO_YELLOW,
                    NEO_YELLOW,
                ) {
                    showAllCustomSheets = true
                    rebuildCustomSheetsList()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(40),
                    )
                }
            )
        }
    }

    private fun toggleCustomPage180(pdfPageIndex: Int) {
        val nextSet = settings.customRotatedPages180.toMutableSet()
        if (!nextSet.add(pdfPageIndex)) nextSet.remove(pdfPageIndex)
        settings = settings.copy(customRotatedPages180 = nextSet)
        renderPreview()
        rebuildCustomSheetsList()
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

    // ─────────────────────────── PREVIEW ANIMATION ───────────────────────────

    private fun startPreviewAnimation() {
        val sheets = currentSheetList()
        if (sheets.isEmpty()) return
        previewAnimJob?.cancel()
        previewAnimJob = uiScope.launch {
            val plan = currentPlan()
            animateAllBtn.text = "■ STOP"
            for (idx in sheets.indices) {
                val sheet = sheets[idx]
                previewSheetIndex = idx
                val frontRot = settings.shouldRotatePage180(sheet.frontPageIndex, sheet.frontPageIndex, plan)
                val backRot = sheet.backPageIndex?.let { settings.shouldRotatePage180(it, it, plan) } ?: false

                val bindFn = {
                    flipSheetPreview.bind(
                        frontLabel = if (sheet.isDuplex) "FRONT • P${sheet.frontPageIndex + 1}" else "PAGE ${sheet.frontPageIndex + 1}",
                        backLabel = sheet.backPageIndex?.let { "BACK • P${it + 1}" } ?: "BLANK",
                        frontThumb = thumbCache[sheet.frontPageIndex],
                        backThumb = sheet.backPageIndex?.let { thumbCache[it] },
                        hasBackPage = sheet.backPageIndex != null,
                        isDuplexSheet = sheet.isDuplex,
                        orientation = plan.orientation,
                        flipDirection = plan.flipDirection,
                        frontRotate180 = frontRot,
                        backRotate180 = backRot,
                        showBack = false,
                    )
                    pairLabelView.text = "Sheet ${sheet.sheetNumber}/${sheets.size}"
                }

                if (idx == 0) {
                    bindFn()
                } else {
                    flipSheetPreview.animateSheetOutAndSwap(bindFn)
                    delay(560L)
                }

                delay(650L)
                if (sheet.isDuplex) {
                    flipSheetPreview.animateFlipTo(true)
                    delay(950L)
                } else {
                    delay(350L)
                }
            }
            previewAnimJob = null
            animateAllBtn.text = "▶ ANIMATE ALL"
            renderPreview()
        }
    }

    private fun stopPreviewAnimation() {
        previewAnimJob?.cancel()
        previewAnimJob = null
        if (::animateAllBtn.isInitialized) animateAllBtn.text = "▶ ANIMATE ALL"
    }

    // ─────────────────────────── FILE PICKING & THUMBNAILS ───────────────────────────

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
            REQ_OPEN_DOCUMENT -> handleFileSelected(uri, sourceTag = null)
            REQ_EXPORT_PRN -> exportPrnToUri(uri)
        }
    }

    private fun handleFileSelected(uri: Uri, sourceTag: String?) {
        stopPreviewAnimation()
        thumbJob?.cancel()
        hiResThumbJob?.cancel()
        recycleHiResThumbs()
        recycleThumbCache()
        isConverting = true
        showAllCustomSheets = false
        bannerMessage = null
        renderAll()
        uiScope.launch {
            try {
                val doc = converter.ingest(uri, settings.paperSize) { status ->
                    uiScope.launch { fileInfoView.text = status }
                }
                document = doc
                settings = settings.copy(
                    customRotatedPages180 = emptySet(),
                    outputLanguage = if (doc.kitkatRawPdfFallback) OutputLanguage.RAW_PDF else settings.outputLanguage,
                )
                previewSheetIndex = 0
                isConverting = false
                // Show concise banner only for Share/conversion notices (filename lives cleanly in loadedFileBar!)
                bannerMessage = listOfNotNull(
                    sourceTag?.let { "$it file ready" },
                    doc.conversionNotice,
                ).joinToString(" • ").ifBlank { null }
                bannerIsError = false
                loadThumbnailsProgressively(doc)
                renderAll()
            } catch (e: Exception) {
                isConverting = false
                showBanner(e.message ?: "Failed to load selected file.", isError = true)
            }
        }
    }

    private fun loadActiveHighResThumbs(sheet: SheetPreview) {
        val doc = document ?: return
        hiResThumbJob?.cancel()
        val fIdx = sheet.frontPageIndex
        val bIdx = sheet.backPageIndex ?: -1
        hiResThumbJob = uiScope.launch {
            val (fb, bb) = withContext(Dispatchers.IO) {
                val f = PclRasterEncoder.renderPreviewThumbnail(doc.pdfFile, fIdx, 720, highRes = true)
                val b = if (bIdx >= 0) PclRasterEncoder.renderPreviewThumbnail(doc.pdfFile, bIdx, 720, highRes = true) else null
                f to b
            }
            recycleHiResThumbs()
            activeHiResFrontIdx = fIdx
            activeHiResFrontBmp = fb
            activeHiResBackIdx = bIdx
            activeHiResBackBmp = bb
            // Update active preview thumbnails smoothly in-place without resetting flip state
            val activeSheet = currentSheetList().getOrNull(previewSheetIndex)
            if (activeSheet?.frontPageIndex == fIdx) {
                flipSheetPreview.frontThumb = fb
                if (activeSheet.backPageIndex == bIdx) flipSheetPreview.backThumb = bb
                flipSheetPreview.invalidate()
            }
        }
    }

    private fun recycleHiResThumbs() {
        activeHiResFrontBmp?.let { if (!it.isRecycled) it.recycle() }
        activeHiResBackBmp?.let { if (!it.isRecycled) it.recycle() }
        activeHiResFrontBmp = null
        activeHiResBackBmp = null
        activeHiResFrontIdx = -1
        activeHiResBackIdx = -1
    }

    private fun loadThumbnailsProgressively(doc: LoadedDocument) {
        thumbJob?.cancel()
        val countToLoad = minOf(doc.pageCount, MAX_CUSTOM_THUMBS)
        thumbJob = uiScope.launch {
            for (i in 0 until countToLoad) {
                val bmp = withContext(Dispatchers.IO) {
                    PclRasterEncoder.renderPreviewThumbnail(doc.pdfFile, i, 320, highRes = false)
                } ?: break
                thumbCache[i] = bmp
                if (i == previewSheetIndex * 2 || i == previewSheetIndex * 2 + 1 || i <= 1) {
                    renderPreview()
                }
                if (settings.sideMode == PrintSideMode.CUSTOM) {
                    updateCustomSheetThumb(i, bmp)
                }
            }
        }
    }

    private fun updateCustomSheetThumb(pdfPageIndex: Int, bmp: Bitmap) {
        for (idx in customSheetPairs.indices) {
            val sp = customSheetPairs[idx]
            val view = customSheetViews.getOrNull(idx) ?: continue
            if (sp.frontPageIndex == pdfPageIndex) {
                view.frontThumb = bmp
                view.invalidate()
            } else if (sp.backPageIndex == pdfPageIndex) {
                view.backThumb = bmp
                view.invalidate()
            }
        }
    }

    private fun recycleThumbCache() {
        for (bmp in thumbCache.values) {
            if (!bmp.isRecycled) bmp.recycle()
        }
        thumbCache.clear()
    }

    // ─────────────────────────── PRINTING + LIVE VISUALIZER ───────────────────────────

    private fun showLivePrintVisualizer(
        doc: LoadedDocument,
        pageIndices: List<Int>,
        plan: ResolvedDuplexPlan,
    ) {
        livePrintDialog?.dismiss()
        livePrintCurrentPlan = plan
        livePrintJobPageIndices = pageIndices
        livePrintTotalPages = pageIndices.size
        livePrintTotalSheets = if (plan.binding != null) (pageIndices.size + 1) / 2 else pageIndices.size
        livePrintLastSheetIdx = -1

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NEO_BG)
            setPadding(dp(14), dp(12), dp(14), dp(14))
        }
        root.addView(
            makeText("LIVE PRINT MONITOR", 12f, NEO_YELLOW, bold = true, mono = true)
        )
        root.addView(
            makeText(
                "${doc.displayName} → ${latestPrinter.displayName}",
                10.5f,
                NEO_MUTED,
                mono = true,
            ).apply { setPadding(0, dp(2), 0, dp(6)) }
        )

        val sheetView = FlipSheetView(this).apply {
            customDesiredHeightDp = 215f
            interactiveSwipe = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        livePrintSheetView = sheetView
        root.addView(sheetView)

        val phaseTxt = makeText("Preparing USB OTG stream...", 12f, NEO_WHITE, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(2))
        }
        livePrintPhaseView = phaseTxt
        root.addView(phaseTxt)

        val metaTxt = makeText(
            buildString {
                append(plan.pjlDuplexLine)
                plan.pjlBindingLine?.let { append(" • ").append(it) }
                if (plan.binding != null) append(" • ").append(plan.flipDirection.shortLabel)
            },
            10f,
            NEO_CYAN,
            mono = true,
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }
        livePrintMetaView = metaTxt
        root.addView(metaTxt)

        val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(10),
            ).apply { bottomMargin = dp(10) }
        }
        livePrintProgressBar = pb
        root.addView(pb)

        val actionBtn = makeButton("CANCEL PRINT", NEO_RED, NEO_WHITE, NEO_BLACK) {
            if (activeJob != null) {
                activeJob?.cancel()
            } else {
                livePrintDialog?.dismiss()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(44),
            )
        }
        livePrintActionBtn = actionBtn
        root.addView(actionBtn)

        livePrintDialog = AlertDialog.Builder(this)
            .setView(root)
            .setCancelable(false)
            .show()
    }

    private fun updateLivePrintSheet(jobIdx: Int, pdfPageIdx: Int, isBackSide: Boolean, rotated180: Boolean) {
        val sv = livePrintSheetView ?: return
        val plan = livePrintCurrentPlan ?: return
        val isDuplex = plan.binding != null
        val sheetIdx = if (isDuplex) jobIdx / 2 else jobIdx
        val sheetNum = sheetIdx + 1
        val frontJobIdx = if (isDuplex) sheetIdx * 2 else jobIdx
        val frontPdfIdx = livePrintJobPageIndices.getOrNull(frontJobIdx) ?: pdfPageIdx
        val backPdfIdx = if (isDuplex) livePrintJobPageIndices.getOrNull(frontJobIdx + 1) else null

        val frontRot = settings.shouldRotatePage180(frontPdfIdx, frontJobIdx, plan)
        val backRot = if (backPdfIdx != null) settings.shouldRotatePage180(backPdfIdx, frontJobIdx + 1, plan) else false

        val bindCurrentFront = {
            sv.bind(
                frontLabel = if (isDuplex) "FRONT • P${frontPdfIdx + 1}" else "PAGE ${frontPdfIdx + 1}",
                backLabel = backPdfIdx?.let { "BACK • P${it + 1}" } ?: "BLANK",
                frontThumb = thumbCache[frontPdfIdx],
                backThumb = backPdfIdx?.let { thumbCache[it] },
                hasBackPage = backPdfIdx != null,
                isDuplexSheet = isDuplex,
                orientation = plan.orientation,
                flipDirection = plan.flipDirection,
                frontRotate180 = frontRot,
                backRotate180 = backRot,
                showBack = false,
            )
        }

        if (sheetIdx != livePrintLastSheetIdx) {
            if (livePrintLastSheetIdx < 0) {
                bindCurrentFront()
            } else {
                sv.animateSheetOutAndSwap(bindCurrentFront)
            }
            livePrintLastSheetIdx = sheetIdx
            livePrintPhaseView?.text = if (isDuplex) {
                "Sheet $sheetNum/$livePrintTotalSheets • Sending FRONT (Page ${pdfPageIdx + 1})..."
            } else {
                "Page ${jobIdx + 1}/$livePrintTotalPages • Sending to printer..."
            }
        } else if (isBackSide && isDuplex) {
            sv.animateFlipTo(true)
            livePrintPhaseView?.text =
                "Sheet $sheetNum/$livePrintTotalSheets • Flipping ${plan.flipDirection.shortLabel} → BACK (Page ${pdfPageIdx + 1})" +
                    if (rotated180) " • 180°" else ""
        }
    }

    private fun startPrintJob() {
        val doc = document ?: run {
            showBanner("Select a PDF, Word, or PowerPoint file first.", isError = true)
            return
        }
        stopPreviewAnimation()
        settings = settings.copy(pageRangeInput = pageRangeInput.text.toString().trim())
        val parsed = PageRangeParser.parse(settings.pageRangeInput, doc.pageCount)
        val pageIndices = parsed.getOrElse {
            showBanner(it.message ?: "Invalid page range.", isError = true)
            return
        }

        val plan = currentPlan()
        bannerMessage = null
        progress = PrintProgress(isPrinting = true, currentPage = 0, totalPages = pageIndices.size, statusMessage = "Opening USB OTG printer...")
        renderAll()
        showLivePrintVisualizer(doc, pageIndices, plan)

        activeJob = uiScope.launch {
            try {
                usbManager.streamJob(
                    onBytesSent = { bytes ->
                        uiScope.launch {
                            progress = progress.copy(bytesSent = bytes)
                            livePrintMetaView?.text = "${bytes / 1024L} KB sent • ${plan.pjlDuplexLine}" +
                                (plan.pjlBindingLine?.let { " • $it" } ?: "")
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
                        onPageEvent = { jobIdx, pdfIdx, isBack, rot180 ->
                            uiScope.launch { updateLivePrintSheet(jobIdx, pdfIdx, isBack, rot180) }
                        },
                    ) { cur, total, msg ->
                        uiScope.launch {
                            progress = progress.copy(currentPage = cur, totalPages = total, statusMessage = msg)
                            livePrintProgressBar?.progress = ((cur.toFloat() / total.coerceAtLeast(1)) * 100f).toInt()
                            renderPrintFooter()
                        }
                    }
                }
                val kb = progress.bytesSent / 1024L
                progress = progress.copy(isPrinting = false, currentPage = pageIndices.size, statusMessage = "Print job completed!")
                livePrintPhaseView?.setTextColor(NEO_GREEN)
                livePrintPhaseView?.text = "✓ SENT ${pageIndices.size} PAGE(S) ($kb KB) TO PRINTER!"
                livePrintProgressBar?.progress = 100
                livePrintActionBtn?.apply {
                    text = "DONE"
                    background = flatBox(NEO_GREEN, NEO_BLACK, 2)
                    setTextColor(NEO_BLACK)
                }
                showBanner("Sent ${pageIndices.size} page(s) cleanly ($kb KB).", isError = false)
            } catch (_: CancellationException) {
                progress = PrintProgress(statusMessage = "Job cancelled.")
                livePrintDialog?.dismiss()
                showBanner("Print job cancelled.", isError = false)
            } catch (e: Exception) {
                progress = PrintProgress(statusMessage = "Failed.")
                livePrintPhaseView?.setTextColor(NEO_RED)
                livePrintPhaseView?.text = "FAILED: ${e.message ?: "Printing failed."}"
                livePrintActionBtn?.apply {
                    text = "CLOSE"
                    background = flatBox(NEO_SURFACE_ALT, NEO_WHITE, 2)
                    setTextColor(NEO_WHITE)
                }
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
            .setTitle("USB Diagnostics (Standalone v${BuildConfig.VERSION_NAME})")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .setNeutralButton("Clear Log") { _, _ -> usbManager.clearLogs() }
            .setOnDismissListener { diagnosticsRefreshFn = null }
            .show()
    }

    private fun checkForUpdatesQuietly() {
        uiScope.launch {
            when (val res = updater.checkForUpdates()) {
                is UpdateCheckResult.UpdateAvailable -> {
                    availableRelease = res.release
                    lastUpdateStatusText = "New version ${res.release.tagName} available on GitHub Releases."
                    refreshSettingsUpdateBadge()
                    renderUpdateBanner()
                }
                is UpdateCheckResult.UpToDate -> {
                    availableRelease = null
                    lastUpdateStatusText = "Up to date (latest: ${res.latestTag})."
                    refreshSettingsUpdateBadge()
                    renderUpdateBanner()
                }
                else -> {
                    // Stay quiet on background check if offline or repo is private without a saved token
                }
            }
        }
    }

    private fun renderUpdateBanner() {
        if (!::updateBannerCard.isInitialized) return
        val rel = availableRelease
        if (rel == null) {
            updateBannerCard.visibility = View.GONE
            return
        }
        updateBannerCard.visibility = View.VISIBLE
        if (!isDownloadingUpdate) {
            updateBannerTextView.setTextColor(NEO_WHITE)
            updateBannerTextView.text = "New version ${rel.tagName} available on GitHub Releases"
            updateBannerProg.visibility = View.GONE
            updateBannerInstallBtn.text = "INSTALL"
            updateBannerInstallBtn.isEnabled = true
            updateBannerInstallBtn.alpha = 1f
        }
    }

    private fun refreshSettingsUpdateBadge() {
        if (!::settingsHeaderBtn.isInitialized) return
        if (availableRelease != null) {
            settingsHeaderBtn.background = flatBox(NEO_YELLOW, NEO_BLACK, 2)
            settingsHeaderBtn.setImageDrawable(GearIconDrawable(NEO_BLACK))
        } else {
            settingsHeaderBtn.background = flatBox(NEO_SURFACE_ALT, NEO_BORDER, 2)
            settingsHeaderBtn.setImageDrawable(GearIconDrawable(NEO_WHITE))
        }
    }

    private fun startDirectUpdateInstall(
        release: UpdateVersionHelper.ReleaseInfo,
        onStatus: (String, Int) -> Unit,
        onProgress: (Int, Boolean) -> Unit,
        onBusyChanged: (Boolean) -> Unit,
    ) {
        if (isDownloadingUpdate) return
        if (!updater.canInstallPackages()) {
            onStatus("Allow 'Install unknown apps', then tap INSTALL again.", NEO_YELLOW)
            updater.buildUnknownSourcesIntent()?.let { runCatching { startActivity(it) } }
            return
        }
        isDownloadingUpdate = true
        onBusyChanged(true)
        onProgress(0, true)
        onStatus("Downloading ${release.tagName} into cache...", NEO_CYAN)

        updateJob = uiScope.launch {
            val dl = updater.downloadUpdateApk(release) { got, total ->
                uiScope.launch {
                    val pct = if (total > 0L) ((got * 100L) / total).toInt().coerceIn(0, 100) else 0
                    onProgress(pct, true)
                    val text = "Downloading ${release.tagName}: ${UpdateVersionHelper.formatBytes(got)}" +
                        (if (total > 0L) " / ${UpdateVersionHelper.formatBytes(total)} ($pct%)" else "")
                    onStatus(text, NEO_CYAN)
                }
            }
            isDownloadingUpdate = false
            onBusyChanged(false)
            dl.onSuccess { apkFile ->
                onProgress(100, true)
                onStatus("Verified! Opening installer… APK auto-deletes after update.", NEO_GREEN)
                try {
                    startActivity(updater.buildInstallIntent(apkFile))
                } catch (e: Exception) {
                    onStatus("Could not launch installer: ${e.message}", NEO_RED)
                }
            }.onFailure { err ->
                onProgress(0, false)
                onStatus(err.message ?: "Update download failed.", NEO_RED)
            }
        }
    }

    private fun showSettingsDialog() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NEO_BG)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        // ── APP UPDATE & CACHE SECTION (GitHub Releases) ──
        val updateCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = flatBox(NEO_SURFACE, NEO_CYAN, 2)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        updateCard.addView(
            makeText("APP UPDATE (GITHUB RELEASES)", 10.5f, NEO_CYAN, bold = true, mono = true)
        )
        val cacheSizeText = makeText(
            "Current: v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE}) • Cache: ${UpdateVersionHelper.formatBytes(updater.measureCacheBytes())}",
            10f,
            NEO_MUTED,
            mono = true,
        ).apply { setPadding(0, dp(3), 0, dp(3)) }
        updateCard.addView(cacheSizeText)

        val updateStatusView = makeText(lastUpdateStatusText, 10.5f, NEO_WHITE).apply {
            setPadding(0, dp(2), 0, dp(6))
        }
        updateCard.addView(updateStatusView)

        val updateProg = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(8),
            ).apply { bottomMargin = dp(6) }
        }
        updateCard.addView(updateProg)

        val updateBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val checkBtn = makeButton("CHECK UPDATES", NEO_SURFACE_ALT, NEO_CYAN, NEO_CYAN) {}
        val installBtn = makeButton(
            availableRelease?.let { "INSTALL ${it.tagName}" } ?: "INSTALL",
            NEO_GREEN,
            NEO_BLACK,
            NEO_BLACK,
        ) {}.apply {
            visibility = if (availableRelease != null) View.VISIBLE else View.GONE
        }
        val clearCacheBtn = makeButton("CLEAR CACHE", NEO_SURFACE_ALT, NEO_WHITE, NEO_BORDER) {}

        checkBtn.layoutParams = weightBtnParams(rightMarginDp = 4)
        checkBtn.textSize = 10f
        installBtn.layoutParams = weightBtnParams(rightMarginDp = 4)
        installBtn.textSize = 10f
        clearCacheBtn.layoutParams = weightBtnParams(rightMarginDp = 0)
        clearCacheBtn.textSize = 10f

        fun refreshCacheLabel() {
            cacheSizeText.text =
                "Current: v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE}) • Cache: ${UpdateVersionHelper.formatBytes(updater.measureCacheBytes())}"
        }

        checkBtn.setOnClickListener {
            if (isCheckingUpdate || isDownloadingUpdate) return@setOnClickListener
            isCheckingUpdate = true
            checkBtn.isEnabled = false
            updateStatusView.setTextColor(NEO_MUTED)
            updateStatusView.text = "Checking GitHub Releases..."
            uiScope.launch {
                val res = updater.checkForUpdates()
                isCheckingUpdate = false
                checkBtn.isEnabled = true
                when (res) {
                    is UpdateCheckResult.UpdateAvailable -> {
                        availableRelease = res.release
                        lastUpdateStatusText = "New release ${res.release.tagName} ready to install!"
                        updateStatusView.setTextColor(NEO_GREEN)
                        updateStatusView.text = buildString {
                            append("★ Update available: ${res.release.tagName}")
                            res.release.apkAsset?.let {
                                append(" (${UpdateVersionHelper.formatBytes(it.sizeBytes)})")
                            }
                            append("\nAPK downloads to cache & auto-deletes after updating.")
                        }
                        installBtn.text = "INSTALL ${res.release.tagName}"
                        installBtn.visibility = View.VISIBLE
                        refreshSettingsUpdateBadge()
                        renderUpdateBanner()
                    }
                    is UpdateCheckResult.UpToDate -> {
                        availableRelease = null
                        lastUpdateStatusText = "✓ Up to date (latest: ${res.latestTag})."
                        updateStatusView.setTextColor(NEO_GREEN)
                        updateStatusView.text = lastUpdateStatusText
                        installBtn.visibility = View.GONE
                        refreshSettingsUpdateBadge()
                        renderUpdateBanner()
                    }
                    is UpdateCheckResult.AuthRequired -> {
                        lastUpdateStatusText = res.message
                        updateStatusView.setTextColor(NEO_YELLOW)
                        updateStatusView.text = res.message
                    }
                    is UpdateCheckResult.Error -> {
                        lastUpdateStatusText = res.message
                        updateStatusView.setTextColor(NEO_RED)
                        updateStatusView.text = res.message
                    }
                }
                refreshCacheLabel()
            }
        }

        installBtn.setOnClickListener {
            val rel = availableRelease ?: return@setOnClickListener
            startDirectUpdateInstall(
                release = rel,
                onStatus = { msg, color ->
                    updateStatusView.setTextColor(color)
                    updateStatusView.text = msg
                },
                onProgress = { pct, visible ->
                    updateProg.visibility = if (visible) View.VISIBLE else View.GONE
                    updateProg.progress = pct
                },
                onBusyChanged = { busy ->
                    installBtn.isEnabled = !busy
                    checkBtn.isEnabled = !busy
                    if (!busy) refreshCacheLabel()
                },
            )
        }

        clearCacheBtn.setOnClickListener {
            uiScope.launch {
                val freed = updater.clearAllCache()
                refreshCacheLabel()
                Toast.makeText(
                    this@MainActivity,
                    "Cleared ${UpdateVersionHelper.formatBytes(freed)} from cache.",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }

        updateBtnRow.addView(checkBtn)
        updateBtnRow.addView(installBtn)
        updateBtnRow.addView(clearCacheBtn)
        updateCard.addView(updateBtnRow)

        // Optional read-only token for private GitHub repository checks
        updateCard.addView(
            makeText("Private Repo Token (optional — never uploaded anywhere except api.github.com)", 9.5f, NEO_MUTED)
                .apply { setPadding(0, dp(8), 0, dp(3)) }
        )
        val tokenRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tokenInput = EditText(this).apply {
            hint = "github_pat_... (read-only)"
            setHintTextColor(NEO_MUTED)
            setTextColor(NEO_WHITE)
            setText(updater.getSavedToken())
            textSize = 11f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            background = flatBox(NEO_BG, NEO_BORDER, 1)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply { rightMargin = dp(4) }
        }
        val saveTokenBtn = makeButton("SAVE", NEO_SURFACE_ALT, NEO_YELLOW, NEO_YELLOW) {
            val valStr = tokenInput.text.toString().trim()
            if (valStr.isEmpty()) updater.clearToken() else updater.saveToken(valStr)
            Toast.makeText(
                this@MainActivity,
                if (valStr.isEmpty()) "Token cleared." else "Token saved locally.",
                Toast.LENGTH_SHORT,
            ).show()
        }.apply {
            textSize = 10f
            setPadding(dp(8), dp(2), dp(8), dp(2))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34))
        }
        tokenRow.addView(tokenInput)
        tokenRow.addView(saveTokenBtn)
        updateCard.addView(tokenRow)

        root.addView(updateCard)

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
            val plan = currentPlan()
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

    /** Resolution-independent crisp Settings gear icon (API 19+ without vector-compat dependency). */
    private class GearIconDrawable(private val tintColor: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = tintColor }
        private val holePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.TRANSPARENT
            xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR)
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val size = minOf(b.width(), b.height()).toFloat()
            if (size <= 0f) return
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val outerR = size * 0.44f
            val bodyR = size * 0.34f
            val holeR = size * 0.16f
            val toothW = size * 0.16f
            val toothH = size * 0.22f

            val saveCount = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                canvas.saveLayer(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), null)
            } else {
                @Suppress("DEPRECATION")
                canvas.saveLayer(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), null, Canvas.ALL_SAVE_FLAG)
            }
            paint.color = tintColor
            for (i in 0 until 8) {
                canvas.save()
                canvas.rotate(i * 45f, cx, cy)
                canvas.drawRect(
                    cx - toothW / 2f,
                    cy - outerR,
                    cx + toothW / 2f,
                    cy - outerR + toothH,
                    paint,
                )
                canvas.restore()
            }
            canvas.drawCircle(cx, cy, bodyR, paint)
            canvas.drawCircle(cx, cy, holeR, holePaint)
            canvas.restoreToCount(saveCount)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
