package com.canonusbprint.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.canonusbprint.data.Ieee1284Info
import com.canonusbprint.data.PrinterPortStatus
import com.canonusbprint.data.UsbConnectionStatus
import com.canonusbprint.data.UsbDeviceSnapshot
import com.canonusbprint.data.UsbPrinterInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Standalone, zero-companion-app USB OTG printer manager for Android 4.4 (API 19) → Android 16.
 *
 * Key upgrades over v1.0.0:
 *  - Dual BroadcastReceivers (RECEIVER_EXPORTED for system attach/detach, RECEIVER_NOT_EXPORTED for permission)
 *  - 1200ms foreground real-time polling for OEM ROMs that suppress USB broadcasts
 *  - Auto-requests USB permission once per newly attached device
 *  - 4-tier universal interface/endpoint selector + manual device override
 *  - Hardware probe: IEEE 1284 GET_DEVICE_ID + GET_PORT_STATUS + optional SOFT_RESET
 *  - Adaptive chunked BULK OUT streaming (4 KB API 19..25, 16 KB API 26+) with retries/backoff + IN drain
 *  - Ring-buffer diagnostic event log for troubleshooting any phone/cable/printer combo
 */
class UsbPrinterManager(private val context: Context) : Closeable {

    companion object {
        const val ACTION_USB_PERMISSION = "com.canonusbprint.USB_PERMISSION"
        private const val POLL_INTERVAL_MS = 1_200L
        private const val TRANSFER_TIMEOUT_MS = 10_000
        private const val MAX_CHUNK_RETRIES = 12
        private const val MAX_LOG_LINES = 140
        private const val REQ_TYPE_PRINTER_IN = 0xA1  // Class | Interface | Device-to-Host
        private const val REQ_TYPE_PRINTER_OUT = 0x21 // Class | Interface | Host-to-Device
        private const val REQ_GET_DEVICE_ID = 0x00
        private const val REQ_GET_PORT_STATUS = 0x01
        private const val REQ_SOFT_RESET = 0x02
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _printerInfo = MutableStateFlow(
        UsbPrinterInfo(
            hasUsbHostFeature = checkUsbHostFeature(),
            apiLevel = Build.VERSION.SDK_INT,
        )
    )
    val printerInfo: StateFlow<UsbPrinterInfo> = _printerInfo.asStateFlow()

    private val _allDevices = MutableStateFlow<List<UsbDeviceSnapshot>>(emptyList())
    val allDevices: StateFlow<List<UsbDeviceSnapshot>> = _allDevices.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val logBuffer = ArrayList<String>(MAX_LOG_LINES)
    private val autoPromptedKeys = HashSet<String>()
    private val cachedIeee1284 = HashMap<String, Ieee1284Info>()
    private val cachedPortStatus = HashMap<String, PrinterPortStatus>()
    private var probedKeys = HashSet<String>()

    private var activeDevice: UsbDevice? = null
    private var manualDeviceName: String? = null
    private var receiversRegistered = false
    private var pollingActive = false
    private var lastPollSignature = ""

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!pollingActive) return
            val sig = buildCurrentDeviceSignature()
            if (sig != lastPollSignature) {
                log("Poll detected USB state change.")
                lastPollSignature = sig
                refreshPrinters(autoRequestPermission = true, forceProbe = false)
            }
            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    private val systemUsbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val device = intent.usbDeviceExtra()
            when (action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    log("System event: USB_DEVICE_ATTACHED ${device?.let { describeShort(it) } ?: "(unknown)"}")
                    refreshPrinters(autoRequestPermission = true, forceProbe = false)
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    log("System event: USB_DEVICE_DETACHED ${device?.let { describeShort(it) } ?: "(unknown)"}")
                    if (device != null) {
                        val key = deviceKey(device)
                        autoPromptedKeys.remove(key)
                        probedKeys.remove(key)
                        cachedIeee1284.remove(key)
                        cachedPortStatus.remove(key)
                        if (manualDeviceName == device.deviceName) {
                            manualDeviceName = null
                        }
                    }
                    if (device == null || device.deviceName == activeDevice?.deviceName) {
                        activeDevice = null
                    }
                    refreshPrinters(autoRequestPermission = false, forceProbe = false)
                }
            }
        }
    }

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != ACTION_USB_PERMISSION) return
            val device = intent.usbDeviceExtra() ?: activeDevice
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (device != null && granted) {
                log("Permission GRANTED for ${describeShort(device)}")
                activeDevice = device
                refreshPrinters(autoRequestPermission = false, forceProbe = true)
            } else if (device != null) {
                log("Permission DENIED for ${describeShort(device)}")
                val snapshot = buildSnapshot(device, isSelected = true)
                _printerInfo.value = buildPermissionRequiredInfo(device, snapshot, denied = true)
            } else {
                log("Permission broadcast received with null device (granted=$granted)")
                refreshPrinters(autoRequestPermission = false, forceProbe = false)
            }
        }
    }

    fun register() {
        if (receiversRegistered) return
        val systemFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        val permFilter = IntentFilter(ACTION_USB_PERMISSION)

        registerReceiverCompat(systemUsbReceiver, systemFilter, exported = true)
        registerReceiverCompat(permissionReceiver, permFilter, exported = false)
        receiversRegistered = true

        log(
            "USB Manager ready • API ${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE}) • " +
                "Host=${checkUsbHostFeature()} • ${Build.MANUFACTURER} ${Build.MODEL}"
        )
        refreshPrinters(autoRequestPermission = true, forceProbe = true)
        lastPollSignature = buildCurrentDeviceSignature()
    }

    private fun registerReceiverCompat(receiver: BroadcastReceiver, filter: IntentFilter, exported: Boolean) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val flag = if (exported) Context.RECEIVER_EXPORTED else Context.RECEIVER_NOT_EXPORTED
                context.registerReceiver(receiver, filter, flag)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, filter)
            }
        } catch (e: Exception) {
            log("Receiver fallback (exported=$exported): ${e.javaClass.simpleName}: ${e.message}")
            @Suppress("UnspecifiedRegisterReceiverFlag")
            runCatching { context.registerReceiver(receiver, filter) }
        }
    }

    fun startPolling() {
        if (pollingActive) return
        pollingActive = true
        lastPollSignature = buildCurrentDeviceSignature()
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    fun stopPolling() {
        pollingActive = false
        mainHandler.removeCallbacks(pollRunnable)
    }

    override fun close() {
        stopPolling()
        ioScope.cancel()
        if (receiversRegistered) {
            runCatching { context.unregisterReceiver(systemUsbReceiver) }
            runCatching { context.unregisterReceiver(permissionReceiver) }
            receiversRegistered = false
        }
    }

    /** Handles USB_DEVICE_ATTACHED intents arriving in onCreate() or onNewIntent(). */
    fun handleIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val device = intent.usbDeviceExtra()
            log("Launch intent USB_DEVICE_ATTACHED: ${device?.let { describeShort(it) } ?: "(null)"}")
            if (device != null) {
                activeDevice = device
                autoPromptedKeys.remove(deviceKey(device))
            }
            refreshPrinters(autoRequestPermission = true, forceProbe = true)
        }
    }

    fun selectDeviceManually(deviceName: String?) {
        manualDeviceName = deviceName
        if (deviceName == null) {
            log("Switched back to AUTO printer detection.")
        } else {
            log("Manual device selected: $deviceName")
        }
        refreshPrinters(autoRequestPermission = true, forceProbe = true)
    }

    fun clearLogs() {
        synchronized(logBuffer) {
            logBuffer.clear()
            _logs.value = emptyList()
        }
    }

    fun exportDiagnosticsText(): String {
        val info = _printerInfo.value
        val devices = _allDevices.value
        val sb = StringBuilder()
        sb.appendLine("=== Canon USB Print v2.0.0 Diagnostics ===")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
        sb.appendLine("USB Host Feature: ${info.hasUsbHostFeature}")
        sb.appendLine("Status: ${info.status} • ${info.displayName}")
        sb.appendLine("Detail: ${info.detail}")
        info.ieee1284?.let { sb.appendLine("IEEE 1284 ID: ${it.raw}") }
        info.portStatus?.let { sb.appendLine("Port Status: 0x${it.rawByte.toString(16).uppercase(Locale.US)} (${it.summary})") }
        sb.appendLine("Attached USB Devices (${devices.size}):")
        if (devices.isEmpty()) {
            sb.appendLine("  (none)")
        } else {
            devices.forEach { d ->
                sb.appendLine(
                    String.format(
                        Locale.US,
                        "  - %s [VID:%04X PID:%04X] cls=0x%02X perm=%s bulkOut=%s tier=%s pkt=%s chunk=%s %s",
                        d.displayTitle,
                        d.vendorId,
                        d.productId,
                        d.deviceClass,
                        d.hasPermission,
                        d.hasBulkOut,
                        d.matchTier ?: "-",
                        d.maxPacketSize ?: "-",
                        d.chunkSizeBytes ?: "-",
                        if (d.isSelected) "<SELECTED>" else "",
                    )
                )
                sb.appendLine("    Interfaces: ${d.interfaceSummary}")
            }
        }
        sb.appendLine("Recent Log:")
        _logs.value.forEach { sb.appendLine("  $it") }
        return sb.toString()
    }

    fun refreshPrinters(autoRequestPermission: Boolean = false, forceProbe: Boolean = false) {
        val devices = safeDeviceList()
        val hasHost = checkUsbHostFeature() || devices.isNotEmpty()
        val printer = pickTargetDevice(devices)
        val selectedName = printer?.deviceName

        val snapshots = devices.map { buildSnapshot(it, isSelected = (it.deviceName == selectedName)) }
        _allDevices.value = snapshots
        lastPollSignature = buildSignature(devices)

        if (printer == null) {
            activeDevice = null
            _printerInfo.value = UsbPrinterInfo(
                status = UsbConnectionStatus.DISCONNECTED,
                displayName = if (hasHost) "Disconnected" else "USB Host Unsupported",
                detail = when {
                    !hasHost -> "This phone/ROM reports no USB Host (OTG). Try an OTG-capable phone or check Developer Options."
                    devices.isEmpty() -> "No USB devices seen. Check OTG adapter, cable & enable OTG in phone Settings."
                    else -> "${devices.size} USB device(s) seen, none matched a Printer BULK OUT. Tap Diagnostics to pick manually."
                },
                allDeviceCount = devices.size,
                hasUsbHostFeature = hasHost,
                apiLevel = Build.VERSION.SDK_INT,
            )
            return
        }

        activeDevice = printer
        val key = deviceKey(printer)
        val snap = snapshots.firstOrNull { it.deviceName == printer.deviceName }
            ?: buildSnapshot(printer, isSelected = true)

        if (hasPermissionSafe(printer)) {
            _printerInfo.value = buildConnectedInfo(printer, snap, hasHost, devices.size)
            if (forceProbe || !probedKeys.contains(key)) {
                probedKeys.add(key)
                probeConnectedDeviceAsync(printer)
            }
        } else {
            _printerInfo.value = buildPermissionRequiredInfo(printer, snap, denied = false, hasHost = hasHost, totalDevices = devices.size)
            if (autoRequestPermission && !autoPromptedKeys.contains(key)) {
                autoPromptedKeys.add(key)
                log("Auto-requesting USB permission for ${describeShort(printer)}")
                requestPermission(printer)
            }
        }
    }

    fun requestPermission(explicitDevice: UsbDevice? = null) {
        val device = explicitDevice ?: activeDevice ?: pickTargetDevice(safeDeviceList()) ?: run {
            refreshPrinters(false)
            return
        }
        autoPromptedKeys.add(deviceKey(device))
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val pi = PendingIntent.getBroadcast(context, 0, intent, flags)
        try {
            usbManager.requestPermission(device, pi)
        } catch (e: Exception) {
            log("requestPermission failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** Sends USB Printer Class SOFT_RESET (0x21, 0x02) to clear a wedged copier spooler. */
    suspend fun sendSoftReset(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val device = activeDevice ?: pickTargetDevice(safeDeviceList())
                ?: throw IOException("No USB printer connected.")
            if (!hasPermissionSafe(device)) {
                throw SecurityException("Grant USB permission first.")
            }
            val selected = findSelectedEndpoint(device, allowFallback = (manualDeviceName == device.deviceName))
                ?: throw IOException("No writable BULK OUT endpoint on ${friendlyName(device)}.")
            val usbInterface = device.getInterface(selected.candidate.interfaceIndex)
            val conn = usbManager.openDevice(device)
                ?: throw IOException("Could not open USB connection.")
            var claimed = false
            try {
                claimed = claimWithRetries(conn, usbInterface)
                if (!claimed) throw IOException("Could not claim printer interface for reset.")
                applyAltInterfaceIfSupported(conn, usbInterface)
                val res = conn.controlTransfer(
                    REQ_TYPE_PRINTER_OUT,
                    REQ_SOFT_RESET,
                    0,
                    usbInterface.id,
                    null,
                    0,
                    2_000,
                )
                val msg = "Soft Reset sent to ${friendlyName(device)} (code=$res)"
                log(msg)
                msg
            } finally {
                if (claimed) runCatching { conn.releaseInterface(usbInterface) }
                runCatching { conn.close() }
            }
        }
    }

    /**
     * Opens a claiming session to the printer's best BULK OUT endpoint and hands an adaptive
     * chunked [OutputStream] to [writer] on [Dispatchers.IO].
     */
    suspend fun streamJob(
        onBytesSent: (Long) -> Unit,
        writer: suspend (OutputStream) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val device = activeDevice ?: pickTargetDevice(safeDeviceList())
            ?: throw IOException("No USB printer connected. Check OTG adapter & printer power.")

        if (!hasPermissionSafe(device)) {
            refreshPrinters(autoRequestPermission = false)
            throw SecurityException("USB permission has not been granted for ${friendlyName(device)}.")
        }

        val allowFallback = manualDeviceName == device.deviceName
        val selected = findSelectedEndpoint(device, allowFallback = allowFallback)
            ?: throw IOException(
                "No usable BULK OUT endpoint found on ${friendlyName(device)}. " +
                    "Open Diagnostics to inspect interfaces."
            )

        val usbInterface = device.getInterface(selected.candidate.interfaceIndex)
        val bulkOut = usbInterface.getEndpoint(selected.candidate.bulkOutEndpointIndex)
        val bulkIn = selected.candidate.bulkInEndpointIndex?.let { usbInterface.getEndpoint(it) }
        val initialChunk = UsbEndpointSelector.computeInitialChunkSize(Build.VERSION.SDK_INT, bulkOut.maxPacketSize)

        log(
            "Opening job stream • ${describeShort(device)} • ${selected.tierLabel} • " +
                "If#${usbInterface.id}/Alt${usbInterface.alternateSetting} • maxPkt=${bulkOut.maxPacketSize} • " +
                "chunk=$initialChunk • bulkIn=${bulkIn != null}"
        )

        val connection: UsbDeviceConnection = usbManager.openDevice(device)
            ?: throw IOException("Could not open USB connection to ${friendlyName(device)}. Try replugging OTG.")

        var claimed = false
        try {
            claimed = claimWithRetries(connection, usbInterface)
            if (!claimed) {
                throw IOException("Failed to claim USB interface (another print app may hold it). Replug USB cable.")
            }
            applyAltInterfaceIfSupported(connection, usbInterface)

            val ctx = currentCoroutineContext()
            val stream = UsbChunkedOutputStream(
                connection = connection,
                bulkOut = bulkOut,
                bulkIn = bulkIn,
                initialChunkSize = initialChunk,
                onCheckCancelled = { ctx.ensureActive() },
                onBytesSent = onBytesSent,
                onLog = { log(it) },
            )
            writer(stream)
            stream.flush()
            drainBulkIn(connection, bulkIn)
            // Short FIFO flush pause so @PJL EOJ leaves the host controller before releaseInterface.
            delay(150L)
            log("Stream completed cleanly (${stream.totalSent} bytes sent).")
        } catch (ce: CancellationException) {
            log("Print job cancelled by user.")
            throw ce
        } catch (e: Exception) {
            log("Stream error: ${e.message}")
            refreshPrinters(autoRequestPermission = false)
            throw IOException(e.message ?: "USB transfer failed — printer may have disconnected.", e)
        } finally {
            if (claimed) runCatching { connection.releaseInterface(usbInterface) }
            runCatching { connection.close() }
        }
    }

    private fun probeConnectedDeviceAsync(device: UsbDevice) {
        ioScope.launch {
            val key = deviceKey(device)
            val allowFallback = manualDeviceName == device.deviceName
            val selected = findSelectedEndpoint(device, allowFallback = allowFallback) ?: return@launch
            val usbInterface = device.getInterface(selected.candidate.interfaceIndex)
            val conn = runCatching { usbManager.openDevice(device) }.getOrNull() ?: return@launch
            var claimed = false
            try {
                claimed = claimWithRetries(conn, usbInterface, attempts = 2)
                if (!claimed) {
                    log("Probe skipped: interface busy on ${describeShort(device)}")
                    return@launch
                }
                applyAltInterfaceIfSupported(conn, usbInterface)

                // IEEE 1284 GET_DEVICE_ID (non-fatal if copier doesn't respond)
                val idBuf = ByteArray(1024)
                val idLen = conn.controlTransfer(
                    REQ_TYPE_PRINTER_IN,
                    REQ_GET_DEVICE_ID,
                    0,
                    usbInterface.id,
                    idBuf,
                    idBuf.size,
                    1_200,
                )
                if (idLen > 2) {
                    UsbEndpointSelector.parseIeee1284DeviceId(idBuf, idLen)?.let { info ->
                        cachedIeee1284[key] = info
                        log("IEEE 1284: ${info.bestName ?: info.raw.take(80)} • CMD=${info.commandSet ?: "?"}")
                    }
                }

                // GET_PORT_STATUS (non-fatal)
                val statusBuf = ByteArray(1)
                val sLen = conn.controlTransfer(
                    REQ_TYPE_PRINTER_IN,
                    REQ_GET_PORT_STATUS,
                    0,
                    usbInterface.id,
                    statusBuf,
                    1,
                    1_000,
                )
                if (sLen == 1) {
                    val ps = UsbEndpointSelector.decodePortStatus(statusBuf[0].toInt())
                    cachedPortStatus[key] = ps
                    log("Port Status: 0x${String.format(Locale.US, "%02X", ps.rawByte)} (${ps.summary})")
                }

                mainHandler.post {
                    if (activeDevice?.deviceName == device.deviceName) {
                        val devices = safeDeviceList()
                        val snap = buildSnapshot(device, isSelected = true)
                        _printerInfo.value = buildConnectedInfo(device, snap, checkUsbHostFeature() || devices.isNotEmpty(), devices.size)
                    }
                }
            } catch (e: Exception) {
                log("Probe note (non-fatal): ${e.message}")
            } finally {
                if (claimed) runCatching { conn.releaseInterface(usbInterface) }
                runCatching { conn.close() }
            }
        }
    }

    private fun claimWithRetries(
        conn: UsbDeviceConnection,
        intf: UsbInterface,
        attempts: Int = 3,
    ): Boolean {
        repeat(attempts) { idx ->
            if (conn.claimInterface(intf, true)) return true
            if (idx < attempts - 1) {
                try {
                    Thread.sleep(150L)
                } catch (_: InterruptedException) {
                    return false
                }
            }
        }
        return false
    }

    private fun applyAltInterfaceIfSupported(conn: UsbDeviceConnection, intf: UsbInterface) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            runCatching { conn.setInterface(intf) }
        }
    }

    private fun drainBulkIn(conn: UsbDeviceConnection, bulkIn: UsbEndpoint?) {
        if (bulkIn == null) return
        val buf = ByteArray(bulkIn.maxPacketSize.coerceIn(64, 512))
        runCatching { conn.bulkTransfer(bulkIn, buf, buf.size, 30) }
    }

    private fun pickTargetDevice(devices: List<UsbDevice>): UsbDevice? {
        if (devices.isEmpty()) return null
        val manual = manualDeviceName
        if (manual != null) {
            devices.firstOrNull { it.deviceName == manual }?.let { return it }
        }
        var bestDevice: UsbDevice? = null
        var bestScore = Int.MIN_VALUE
        for (d in devices) {
            val sel = findSelectedEndpoint(d, allowFallback = false)
            if (sel != null) {
                val vendorBonus = if (d.vendorId == 0x04A9) 500 else if (UsbEndpointSelector.isKnownPrinterVendor(d.vendorId)) 200 else 0
                val total = sel.score + vendorBonus
                if (total > bestScore) {
                    bestScore = total
                    bestDevice = d
                }
            } else if (UsbEndpointSelector.isKnownPrinterVendor(d.vendorId) && bestDevice == null) {
                bestDevice = d
            }
        }
        return bestDevice
    }

    private fun findSelectedEndpoint(
        device: UsbDevice,
        allowFallback: Boolean,
    ): UsbEndpointSelector.SelectedEndpoint? {
        val candidates = collectCandidates(device)
        return UsbEndpointSelector.selectBestEndpoint(device.vendorId, candidates, allowFallback)
    }

    private fun collectCandidates(device: UsbDevice): List<UsbEndpointSelector.InterfaceCandidate> {
        val out = ArrayList<UsbEndpointSelector.InterfaceCandidate>()
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            var bulkOutIdx: Int? = null
            var bulkOutMaxPkt = 0
            var bulkInIdx: Int? = null
            for (j in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(j)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_OUT && bulkOutIdx == null) {
                        bulkOutIdx = j
                        bulkOutMaxPkt = ep.maxPacketSize
                    } else if (ep.direction == UsbConstants.USB_DIR_IN && bulkInIdx == null) {
                        bulkInIdx = j
                    }
                }
            }
            if (bulkOutIdx != null) {
                out.add(
                    UsbEndpointSelector.InterfaceCandidate(
                        interfaceIndex = i,
                        interfaceId = intf.id,
                        alternateSetting = intf.alternateSetting,
                        interfaceClass = intf.interfaceClass,
                        interfaceSubclass = intf.interfaceSubclass,
                        interfaceProtocol = intf.interfaceProtocol,
                        bulkOutEndpointIndex = bulkOutIdx,
                        bulkOutMaxPacketSize = bulkOutMaxPkt,
                        bulkInEndpointIndex = bulkInIdx,
                    )
                )
            }
        }
        return out
    }

    private fun buildSnapshot(device: UsbDevice, isSelected: Boolean): UsbDeviceSnapshot {
        val sel = findSelectedEndpoint(device, allowFallback = true)
        val autoSel = findSelectedEndpoint(device, allowFallback = false)
        val effectiveSel = autoSel ?: if (isSelected && manualDeviceName == device.deviceName) sel else null
        val summaryParts = ArrayList<String>()
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            summaryParts.add(
                String.format(
                    Locale.US,
                    "If%d(cls=0x%02X,p=%d,alt=%d,ep=%d)",
                    intf.id,
                    intf.interfaceClass,
                    intf.interfaceProtocol,
                    intf.alternateSetting,
                    intf.endpointCount,
                )
            )
        }
        val chunk = effectiveSel?.let {
            UsbEndpointSelector.computeInitialChunkSize(Build.VERSION.SDK_INT, it.candidate.bulkOutMaxPacketSize)
        }
        return UsbDeviceSnapshot(
            deviceName = device.deviceName,
            vendorId = device.vendorId,
            productId = device.productId,
            vendorLabel = UsbEndpointSelector.vendorName(device.vendorId),
            productName = productNameSafe(device),
            manufacturerName = manufacturerNameSafe(device),
            deviceClass = device.deviceClass,
            deviceSubclass = device.deviceSubclass,
            deviceProtocol = device.deviceProtocol,
            interfaceSummary = if (summaryParts.isEmpty()) "none" else summaryParts.joinToString(", "),
            matchTier = (autoSel ?: sel)?.matchTier,
            tierLabel = (autoSel ?: sel)?.tierLabel,
            maxPacketSize = (autoSel ?: sel)?.candidate?.bulkOutMaxPacketSize,
            chunkSizeBytes = chunk,
            hasPermission = hasPermissionSafe(device),
            hasBulkOut = sel != null,
            isSelected = isSelected,
        )
    }

    private fun buildConnectedInfo(
        device: UsbDevice,
        snap: UsbDeviceSnapshot,
        hasHost: Boolean,
        totalDevices: Int,
    ): UsbPrinterInfo {
        val key = deviceKey(device)
        val ieee = cachedIeee1284[key]
        val ps = cachedPortStatus[key]
        val allowFallback = manualDeviceName == device.deviceName
        val sel = findSelectedEndpoint(device, allowFallback = allowFallback)
        val chunk = sel?.let {
            UsbEndpointSelector.computeInitialChunkSize(Build.VERSION.SDK_INT, it.candidate.bulkOutMaxPacketSize)
        }
        val name = ieee?.bestName ?: friendlyName(device)
        val detail = if (sel != null) {
            buildString {
                append(String.format(Locale.US, "VID:%04X PID:%04X • %s", device.vendorId, device.productId, sel.tierLabel))
                if (chunk != null) append(" • ${chunk / 1024}KB")
                if (ps != null) append(" • ${ps.summary}")
            }
        } else {
            "Connected, but no usable BULK OUT endpoint matched. Open Diagnostics to inspect."
        }
        return UsbPrinterInfo(
            status = if (sel != null) UsbConnectionStatus.CONNECTED else UsbConnectionStatus.ERROR,
            deviceName = device.deviceName,
            displayName = name,
            vendorId = device.vendorId,
            productId = device.productId,
            vendorLabel = snap.vendorLabel,
            detail = detail,
            interfaceSummary = snap.interfaceSummary,
            matchTier = sel?.matchTier,
            tierLabel = sel?.tierLabel,
            chunkSizeBytes = chunk,
            ieee1284 = ieee,
            portStatus = ps,
            allDeviceCount = totalDevices,
            hasUsbHostFeature = hasHost,
            apiLevel = Build.VERSION.SDK_INT,
            isManualSelection = allowFallback,
        )
    }

    private fun buildPermissionRequiredInfo(
        device: UsbDevice,
        snap: UsbDeviceSnapshot,
        denied: Boolean,
        hasHost: Boolean = checkUsbHostFeature(),
        totalDevices: Int = safeDeviceList().size,
    ): UsbPrinterInfo {
        return UsbPrinterInfo(
            status = UsbConnectionStatus.PERMISSION_REQUIRED,
            deviceName = device.deviceName,
            displayName = friendlyName(device),
            vendorId = device.vendorId,
            productId = device.productId,
            vendorLabel = snap.vendorLabel,
            detail = if (denied) {
                "USB permission denied. Tap ALLOW to grant standalone printing access."
            } else {
                String.format(
                    Locale.US,
                    "Tap ALLOW • VID:%04X PID:%04X • %s",
                    device.vendorId,
                    device.productId,
                    snap.tierLabel ?: "USB Device",
                )
            },
            interfaceSummary = snap.interfaceSummary,
            matchTier = snap.matchTier,
            tierLabel = snap.tierLabel,
            allDeviceCount = totalDevices,
            hasUsbHostFeature = hasHost,
            apiLevel = Build.VERSION.SDK_INT,
            isManualSelection = manualDeviceName == device.deviceName,
        )
    }

    private fun friendlyName(device: UsbDevice): String {
        val prod = productNameSafe(device).orEmpty()
        val mfg = manufacturerNameSafe(device).orEmpty()
        val knownVendor = UsbEndpointSelector.vendorName(device.vendorId)
        return when {
            prod.isNotBlank() && mfg.isNotBlank() && !prod.startsWith(mfg, ignoreCase = true) -> "$mfg $prod"
            prod.isNotBlank() -> prod
            device.vendorId == 0x04A9 -> "Canon imageRUNNER (iR3225/iR3235)"
            knownVendor != null -> "$knownVendor USB Printer"
            else -> String.format(Locale.US, "USB Printer (%04X:%04X)", device.vendorId, device.productId)
        }
    }

    private fun describeShort(device: UsbDevice): String =
        String.format(Locale.US, "%s [%04X:%04X]", friendlyName(device), device.vendorId, device.productId)

    private fun deviceKey(device: UsbDevice): String =
        "${device.deviceName}|${device.vendorId}|${device.productId}"

    private fun safeDeviceList(): List<UsbDevice> =
        runCatching { usbManager.deviceList.values.toList() }.getOrDefault(emptyList())

    private fun hasPermissionSafe(device: UsbDevice): Boolean =
        runCatching { usbManager.hasPermission(device) }.getOrDefault(false)

    private fun checkUsbHostFeature(): Boolean =
        runCatching { context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST) }.getOrDefault(false)

    private fun productNameSafe(device: UsbDevice): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            runCatching { device.productName?.trim()?.takeIf { it.isNotEmpty() } }.getOrNull()
        } else {
            null
        }

    private fun manufacturerNameSafe(device: UsbDevice): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            runCatching { device.manufacturerName?.trim()?.takeIf { it.isNotEmpty() } }.getOrNull()
        } else {
            null
        }

    private fun buildCurrentDeviceSignature(): String = buildSignature(safeDeviceList())

    private fun buildSignature(devices: List<UsbDevice>): String =
        devices.sortedBy { it.deviceName }.joinToString(";") {
            "${it.deviceName}:${it.vendorId}:${it.productId}:${hasPermissionSafe(it)}"
        }

    private fun log(message: String) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val line = "[$ts] $message"
        synchronized(logBuffer) {
            if (logBuffer.size >= MAX_LOG_LINES) logBuffer.removeAt(0)
            logBuffer.add(line)
            _logs.value = logBuffer.toList()
        }
    }

    @Suppress("DEPRECATION")
    private fun Intent.usbDeviceExtra(): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    /**
     * Adaptive chunked BULK OUT stream with backoff retries, chunk step-down for legacy usbfs
     * / sleeping copiers, and optional non-blocking BULK IN drain so bidirectional firmware never stalls.
     */
    private class UsbChunkedOutputStream(
        private val connection: UsbDeviceConnection,
        private val bulkOut: UsbEndpoint,
        private val bulkIn: UsbEndpoint?,
        initialChunkSize: Int,
        private val onCheckCancelled: () -> Unit,
        private val onBytesSent: (Long) -> Unit,
        private val onLog: (String) -> Unit,
    ) : OutputStream() {
        private var currentChunkSize = initialChunkSize
        private val buffer = ByteArray(initialChunkSize)
        private val inDrainBuf = if (bulkIn != null) ByteArray(bulkIn.maxPacketSize.coerceIn(64, 512)) else ByteArray(0)
        private var pos = 0
        var totalSent = 0L
            private set
        private var chunkCounter = 0

        override fun write(b: Int) {
            if (pos >= buffer.size) flush()
            buffer[pos++] = b.toByte()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var remaining = len
            var offset = off
            while (remaining > 0) {
                if (pos == buffer.size) flush()
                val copyLen = minOf(remaining, buffer.size - pos)
                System.arraycopy(b, offset, buffer, pos, copyLen)
                pos += copyLen
                offset += copyLen
                remaining -= copyLen
            }
        }

        override fun flush() {
            if (pos == 0) return
            var offset = 0
            while (offset < pos) {
                onCheckCancelled()
                val targetLen = minOf(currentChunkSize, pos - offset)
                val slice = if (offset == 0 && targetLen == buffer.size) {
                    buffer
                } else {
                    buffer.copyOfRange(offset, offset + targetLen)
                }

                var transferred = -1
                var attempts = 0
                var attemptLen = targetLen
                var lastErr = 0

                while (attempts < MAX_CHUNK_RETRIES) {
                    onCheckCancelled()
                    val bufToSend = if (attemptLen == slice.size) slice else slice.copyOf(attemptLen)
                    transferred = connection.bulkTransfer(bulkOut, bufToSend, attemptLen, TRANSFER_TIMEOUT_MS)
                    if (transferred > 0) break
                    lastErr = transferred
                    attempts++
                    // Drain any waiting printer status bytes that can stall Canon bidir queues
                    if (bulkIn != null) {
                        runCatching { connection.bulkTransfer(bulkIn, inDrainBuf, inDrainBuf.size, 30) }
                    }
                    val nextLen = UsbEndpointSelector.nextSmallerChunk(attemptLen, bulkOut.maxPacketSize)
                    if (nextLen < attemptLen) {
                        onLog("USB retry #$attempts (code=$lastErr): stepping chunk $attemptLen -> $nextLen bytes")
                        attemptLen = nextLen
                        currentChunkSize = nextLen
                    }
                    try {
                        Thread.sleep((120L * attempts).coerceAtMost(600L))
                    } catch (_: InterruptedException) {
                        throw IOException("USB transfer interrupted.")
                    }
                }

                if (transferred <= 0) {
                    throw IOException(
                        "USB bulkTransfer failed after $MAX_CHUNK_RETRIES retries (code=$lastErr, chunk=$attemptLen B). " +
                            "Check OTG cable, paper tray, or tap Soft Reset in Diagnostics."
                    )
                }

                offset += transferred
                totalSent += transferred
                chunkCounter++
                onBytesSent(totalSent)

                // Periodically drain IN backchannel during long jobs
                if (bulkIn != null && (chunkCounter and 0x0F) == 0) {
                    runCatching { connection.bulkTransfer(bulkIn, inDrainBuf, inDrainBuf.size, 15) }
                }
            }
            pos = 0
        }
    }
}
