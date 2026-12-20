package com.canonusbprint.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import com.canonusbprint.data.UsbConnectionStatus
import com.canonusbprint.data.UsbPrinterInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream

/**
 * Manages USB OTG discovery, permission prompts, interface claiming, and chunked
 * 16 KB BULK OUT streaming to USB Printer Class (0x07) devices such as the Canon iR3225 / iR3235.
 */
class UsbPrinterManager(private val context: Context) : Closeable {

    companion object {
        const val ACTION_USB_PERMISSION = "com.canonusbprint.USB_PERMISSION"
        const val CANON_VENDOR_ID = 0x04A9 // 1193
        const val CHUNK_SIZE_BYTES = 16 * 1024 // 16 KB safe USB bulk transfer buffer
        private const val TRANSFER_TIMEOUT_MS = 10_000
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager

    private val _printerInfo = MutableStateFlow(UsbPrinterInfo())
    val printerInfo: StateFlow<UsbPrinterInfo> = _printerInfo.asStateFlow()

    private var activeDevice: UsbDevice? = null
    private var receiverRegistered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_USB_PERMISSION -> {
                    val device = intent.usbDeviceExtra()
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (device != null && granted) {
                        activeDevice = device
                        _printerInfo.value = buildConnectedInfo(device)
                    } else if (device != null) {
                        _printerInfo.value = UsbPrinterInfo(
                            status = UsbConnectionStatus.PERMISSION_REQUIRED,
                            deviceName = device.deviceName,
                            displayName = friendlyName(device),
                            vendorId = device.vendorId,
                            productId = device.productId,
                            detail = "USB permission denied. Tap Retry to allow printing.",
                        )
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> refreshPrinters(autoRequestPermission = true)
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val detached = intent.usbDeviceExtra()
                    if (detached == null || detached.deviceName == activeDevice?.deviceName) {
                        activeDevice = null
                        refreshPrinters(autoRequestPermission = false)
                    }
                }
            }
        }
    }

    fun register() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(usbReceiver, filter)
        }
        receiverRegistered = true
        refreshPrinters(autoRequestPermission = false)
    }

    override fun close() {
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(usbReceiver) }
            receiverRegistered = false
        }
    }

    fun refreshPrinters(autoRequestPermission: Boolean = false) {
        val printer = findCompatiblePrinter()
        if (printer == null) {
            activeDevice = null
            _printerInfo.value = UsbPrinterInfo(
                status = UsbConnectionStatus.DISCONNECTED,
                displayName = "Disconnected",
                detail = "Attach Canon iR3225 / iR3235 over USB OTG cable.",
            )
            return
        }
        activeDevice = printer
        if (usbManager.hasPermission(printer)) {
            _printerInfo.value = buildConnectedInfo(printer)
        } else {
            _printerInfo.value = UsbPrinterInfo(
                status = UsbConnectionStatus.PERMISSION_REQUIRED,
                deviceName = printer.deviceName,
                displayName = friendlyName(printer),
                vendorId = printer.vendorId,
                productId = printer.productId,
                detail = "Permission required to send print jobs over USB.",
            )
            if (autoRequestPermission) {
                requestPermission()
            }
        }
    }

    fun requestPermission() {
        val device = activeDevice ?: findCompatiblePrinter() ?: run {
            refreshPrinters(false)
            return
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getBroadcast(
            context,
            0,
            Intent(ACTION_USB_PERMISSION).setPackage(context.packageName),
            flags,
        )
        usbManager.requestPermission(device, pi)
    }

    /**
     * Opens a claiming session to the printer's BULK OUT endpoint and hands a chunked
     * [OutputStream] to [writer] on [Dispatchers.IO]. Safely closes & releases even if cancelled
     * or if the USB cable is unplugged mid-job.
     */
    suspend fun streamJob(
        onBytesSent: (Long) -> Unit,
        writer: suspend (OutputStream) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val device = activeDevice ?: findCompatiblePrinter()
            ?: throw IOException("No USB printer connected. Plug in Canon iR3225/iR3235 via OTG.")

        if (!usbManager.hasPermission(device)) {
            _printerInfo.value = UsbPrinterInfo(
                status = UsbConnectionStatus.PERMISSION_REQUIRED,
                deviceName = device.deviceName,
                displayName = friendlyName(device),
                vendorId = device.vendorId,
                productId = device.productId,
                detail = "Grant USB permission before printing.",
            )
            throw SecurityException("USB permission has not been granted for ${friendlyName(device)}.")
        }

        val (usbInterface, bulkOut) = findPrinterEndpoint(device)
            ?: throw IOException("Device ${friendlyName(device)} does not expose a Printer Class (0x07) BULK OUT endpoint.")

        val connection: UsbDeviceConnection = usbManager.openDevice(device)
            ?: throw IOException("Could not open USB connection to ${friendlyName(device)}.")

        var claimed = false
        try {
            claimed = connection.claimInterface(usbInterface, true)
            if (!claimed) {
                throw IOException("Failed to claim USB printer interface.")
            }

            val ctx = currentCoroutineContext()
            val stream = UsbChunkedOutputStream(
                connection = connection,
                endpoint = bulkOut,
                onCheckCancelled = { ctx.ensureActive() },
                onBytesSent = onBytesSent,
            )
            writer(stream)
            stream.flush()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            // Re-check device presence on transfer error (handles mid-job unplug cleanly)
            refreshPrinters(false)
            throw IOException(e.message ?: "USB transfer failed — printer may have disconnected.", e)
        } finally {
            if (claimed) {
                runCatching { connection.releaseInterface(usbInterface) }
            }
            runCatching { connection.close() }
        }
    }

    private fun findCompatiblePrinter(): UsbDevice? {
        val devices = usbManager.deviceList.values
        // Prefer Canon vendor ID first, then any USB Printer Class (0x07) device.
        return devices.firstOrNull {
            it.vendorId == CANON_VENDOR_ID && findPrinterEndpoint(it) != null
        } ?: devices.firstOrNull {
            findPrinterEndpoint(it) != null
        } ?: devices.firstOrNull {
            it.vendorId == CANON_VENDOR_ID
        }
    }

    private fun findPrinterEndpoint(device: UsbDevice): Pair<UsbInterface, UsbEndpoint>? {
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            val isPrinter = intf.interfaceClass == UsbConstants.USB_CLASS_PRINTER
            if (!isPrinter) continue
            for (j in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(j)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                    ep.direction == UsbConstants.USB_DIR_OUT
                ) {
                    return intf to ep
                }
            }
        }
        return null
    }

    private fun buildConnectedInfo(device: UsbDevice): UsbPrinterInfo {
        val name = friendlyName(device)
        val hasEp = findPrinterEndpoint(device) != null
        return UsbPrinterInfo(
            status = if (hasEp) UsbConnectionStatus.CONNECTED else UsbConnectionStatus.ERROR,
            deviceName = device.deviceName,
            displayName = name,
            vendorId = device.vendorId,
            productId = device.productId,
            detail = if (hasEp) {
                String.format("Ready • VID:%04X PID:%04X • USB 0x07 BULK OUT", device.vendorId, device.productId)
            } else {
                "Connected, but no USB Printer Class (0x07) BULK OUT endpoint found."
            },
        )
    }

    private fun friendlyName(device: UsbDevice): String {
        val prod = runCatching { device.productName }.getOrNull()?.trim().orEmpty()
        val mfg = runCatching { device.manufacturerName }.getOrNull()?.trim().orEmpty()
        return when {
            prod.isNotBlank() && mfg.isNotBlank() && !prod.startsWith(mfg, ignoreCase = true) -> "$mfg $prod"
            prod.isNotBlank() -> prod
            device.vendorId == CANON_VENDOR_ID -> "Canon imageRUNNER (iR3225/iR3235)"
            else -> "USB Printer (${String.format("%04X:%04X", device.vendorId, device.productId)})"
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

    private class UsbChunkedOutputStream(
        private val connection: UsbDeviceConnection,
        private val endpoint: UsbEndpoint,
        private val onCheckCancelled: () -> Unit,
        private val onBytesSent: (Long) -> Unit,
    ) : OutputStream() {
        private val buffer = ByteArray(CHUNK_SIZE_BYTES)
        private var pos = 0
        private var totalSent = 0L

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
                val chunk = minOf(CHUNK_SIZE_BYTES, pos - offset)
                val slice = if (offset == 0 && chunk == buffer.size) {
                    buffer
                } else {
                    buffer.copyOfRange(offset, offset + chunk)
                }
                val transferred = connection.bulkTransfer(endpoint, slice, chunk, TRANSFER_TIMEOUT_MS)
                if (transferred <= 0) {
                    throw IOException("USB bulkTransfer failed (code=$transferred). Check cable or printer paper/status.")
                }
                offset += transferred
                totalSent += transferred
                onBytesSent(totalSent)
            }
            pos = 0
        }
    }
}
