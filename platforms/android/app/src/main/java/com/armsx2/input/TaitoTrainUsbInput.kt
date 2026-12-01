package com.armsx2.input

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
import android.hardware.usb.UsbRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.armsx2.runtime.MainActivityRuntime
import kr.co.iefriends.pcsx2.NativeApp
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

/**
 * Direct Android UsbManager driver for the Taito Densha de Go! Shinkansen Controller
 * (TCPP-20011, USB ID 0ae4:0005, TAITO_DENSYA_CON_T02).
 *
 * The controller exposes a Vendor-Specific device class and a HID interface with no HID
 * report descriptor (wTotalLength = 25), so Android/Linux usbhid never exposes it as a
 * standard gamepad. Claiming the interface over UsbManager lets us:
 *   1. Read 6-byte interrupt IN reports from EP 0x81 without root.
 *   2. Filter transient 0x00 / 0xFF between-detent values per axis so notches never jump.
 *   3. Map the horn pedal (byte[2] < 0x80) onto C and forward directly to TrainController.
 *   4. Forward 8-byte 0x40 / 0x09 / 0x0301 control transfers (speedometer, ATC, door lamp,
 *      handle rumble) back to the physical controller.
 */
object TaitoTrainUsbInput {
    private const val TAG = "ARMSX2TaitoTrain"

    private const val VENDOR_TAITO = 0x0AE4
    private const val PRODUCT_SHINKANSEN = 0x0005
    private const val TRAIN_DEVICE_TYPE = "TrainController"
    private const val SUBTYPE_SHINKANSEN = 1

    private const val REPORT_SIZE = 6
    private const val INITIAL_BRAKE = 0x1C // NB
    private const val INITIAL_POWER = 0x12 // N
    private const val INITIAL_HAT = 8      // center

    private const val ACTION_PERMISSION = "com.armsx2.action.USB_TAITO_TRAIN_PERMISSION"

    private val main = Handler(Looper.getMainLooper())

    @Volatile private var session: Session? = null
    private val skipped = mutableSetOf<String>()
    private var permissionPending: String? = null
    private var receiver: BroadcastReceiver? = null
    private var appContext: Context? = null

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        appContext = app
        if (receiver == null) {
            val r = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    when (intent.action) {
                        ACTION_PERMISSION -> {
                            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                            val name = device?.deviceName ?: permissionPending
                            if (name == permissionPending) permissionPending = null
                            if (name != null && !intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                                skipped.add(name)
                            }
                            refresh(app)
                        }
                        UsbManager.ACTION_USB_DEVICE_ATTACHED -> refresh(app)
                        UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                            val gone = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                            if (gone != null) {
                                skipped.remove(gone.deviceName)
                                if (gone.deviceName == permissionPending) permissionPending = null
                                if (gone.deviceName == session?.deviceName) closeSession()
                            } else {
                                closeSession()
                            }
                            refresh(app)
                        }
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(ACTION_PERMISSION)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    app.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    app.registerReceiver(r, filter)
                }
                receiver = r
            }
        }
        refresh(app)
    }

    fun stop() {
        closeSession()
        skipped.clear()
        permissionPending = null
        receiver?.let { r -> runCatching { appContext?.unregisterReceiver(r) } }
        receiver = null
    }

    /** Called once NativeApp.initializeOnce and UsbDevices.applyAtBoot have finished. */
    fun onNativeReady() {
        if (session != null) ensureTrainControllerAttached()
    }

    /** Called from NativeApp.onTrainControlOutput on the IOP thread (must not block or throw). */
    fun onOutputReport(port: Int, word0: Int, word1: Int) {
        val current = session ?: return
        if (port != targetPort()) return
        current.queueOutput(word0, word1)
    }

    private fun targetPort(): Int = when {
        UsbDevices.portType[0].value == TRAIN_DEVICE_TYPE -> 0
        UsbDevices.portType[1].value == TRAIN_DEVICE_TYPE -> 1
        else -> 0
    }

    private fun ensureTrainControllerAttached() {
        main.post {
            if (!MainActivityRuntime.nativeReady.value) return@post
            if (UsbDevices.portType[0].value != TRAIN_DEVICE_TYPE &&
                UsbDevices.portType[1].value != TRAIN_DEVICE_TYPE &&
                UsbDevices.portType[0].value == UsbDevices.NONE
            ) {
                UsbDevices.setType(0, TRAIN_DEVICE_TYPE)
                UsbDevices.setSubtype(0, SUBTYPE_SHINKANSEN)
                Log.i(TAG, "Auto-attached TrainController (Shinkansen) on USB port 1")
            }
        }
    }

    private fun closeSession() {
        val current = session ?: return
        session = null
        current.stop()
    }

    private fun refresh(ctx: Context) {
        val usb = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        val devices = usb.deviceList.values.filter {
            it.vendorId == VENDOR_TAITO && it.productId == PRODUCT_SHINKANSEN
        }
        val names = devices.mapTo(mutableSetOf()) { it.deviceName }
        session?.let { if (it.deviceName !in names) closeSession() }
        skipped.retainAll(names)
        if (permissionPending !in names) permissionPending = null

        val device = devices.minByOrNull { it.deviceId } ?: return
        val name = device.deviceName
        if (session?.deviceName == name || name in skipped || permissionPending != null) return

        if (!usb.hasPermission(device)) {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val intent = PendingIntent.getBroadcast(
                ctx, device.deviceId, Intent(ACTION_PERMISSION).setPackage(ctx.packageName), flags,
            )
            permissionPending = name
            if (runCatching { usb.requestPermission(device, intent) }.isFailure) {
                permissionPending = null
                skipped.add(name)
            }
            return
        }

        val opened = openSession(usb, device)
        if (opened == null) {
            skipped.add(name)
            Log.w(TAG, "Failed to open Taito Shinkansen Controller at $name")
            return
        }
        session = opened
        if (MainActivityRuntime.nativeReady.value) {
            runCatching { NativeApp.usbTrainResetOutputCache() }
            ensureTrainControllerAttached()
        }
        opened.start()
        Log.i(TAG, "Connected Taito Shinkansen Controller (${device.productName ?: name})")
    }

    private fun openSession(usb: UsbManager, device: UsbDevice): Session? {
        if (device.interfaceCount == 0) return null
        val iface = (0 until device.interfaceCount).asSequence().map(device::getInterface)
            .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_HID }
            ?: device.getInterface(0)
        val endpoint = (0 until iface.endpointCount).asSequence().map(iface::getEndpoint)
            .firstOrNull {
                it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_INT
            } ?: return null

        val connection = usb.openDevice(device) ?: return null
        val request = UsbRequest()
        var opened = false
        try {
            if (!connection.claimInterface(iface, true)) return null
            if (!request.initialize(connection, endpoint)) return null
            val created = Session(device.deviceName, connection, iface, request, endpoint)
            opened = true
            return created
        } finally {
            if (!opened) {
                runCatching { request.close() }
                runCatching { connection.releaseInterface(iface) }
                connection.close()
            }
        }
    }

    private class Session(
        val deviceName: String,
        private val connection: UsbDeviceConnection,
        private val iface: UsbInterface,
        private val request: UsbRequest,
        endpoint: UsbEndpoint,
    ) {
        private val buffer = ByteBuffer.allocateDirect(maxOf(REPORT_SIZE, endpoint.maxPacketSize))
        private val report = ByteArray(REPORT_SIZE)
        @Volatile private var active = true

        private val outputLock = Object()
        private var pendingWord0 = 0
        private var pendingWord1 = 0
        private var hasPendingOutput = false

        private var lastValidBrake = INITIAL_BRAKE
        private var lastValidPower = INITIAL_POWER

        private var sentPort = -1
        private var sentBrake = -1
        private var sentPower = -1
        private var sentHat = -1
        private var sentButtons = -1

        fun start() {
            Thread(::readLoop, "taito-train-usb-in").apply { isDaemon = true; start() }
            Thread(::writeLoop, "taito-train-usb-out").apply { isDaemon = true; start() }
        }

        fun queueOutput(word0: Int, word1: Int) {
            if (!active) return
            synchronized(outputLock) {
                pendingWord0 = word0
                pendingWord1 = word1
                hasPendingOutput = true
                outputLock.notifyAll()
            }
        }

        private fun readLoop() {
            try {
                while (active) {
                    if (!queueRequest()) break
                    val completed = waitForReport() ?: break
                    if (completed !== request) break
                    val size = buffer.position()
                    if (size >= REPORT_SIZE) {
                        buffer.flip()
                        buffer.get(report)
                        processReport(report)
                    }
                }
            } catch (error: RuntimeException) {
                if (active) Log.w(TAG, "Taito train input reader stopped", error)
            } finally {
                stop()
                runCatching { request.close() }
                main.post {
                    if (session === this@Session) {
                        session = null
                        appContext?.let(::refresh)
                    }
                }
            }
        }

        private fun waitForReport(): UsbRequest? {
            while (active) {
                try {
                    return connection.requestWait(250)
                } catch (_: TimeoutException) {
                    // Keep the same interrupt UsbRequest queued until a report arrives or stop() runs.
                }
            }
            return null
        }

        @Synchronized
        private fun queueRequest(): Boolean {
            if (!active) return false
            buffer.clear()
            return request.queue(buffer)
        }

        private fun processReport(bytes: ByteArray) {
            val rawBrake = bytes[0].toInt() and 0xFF
            val rawPower = bytes[1].toInt() and 0xFF
            val rawHorn = bytes[2].toInt() and 0xFF
            val rawHat = bytes[3].toInt() and 0xFF
            val rawButtons = bytes[4].toInt() and 0xFF

            // Hold the last valid notch per axis: 0x00 occurs at power-on scan and 0xFF between detents.
            if (rawBrake != 0x00 && rawBrake != 0xFF) lastValidBrake = rawBrake
            if (rawPower != 0x00 && rawPower != 0xFF) lastValidPower = rawPower

            // Map horn pedal (byte[2] < 0x80) onto button C (bit 0x02).
            val buttons = (rawButtons and 0x3F) or if (rawHorn < 0x80) 0x02 else 0
            val hat = if (rawHat in 0..8) rawHat else INITIAL_HAT

            if (!MainActivityRuntime.nativeReady.value) return
            val port = targetPort()
            if (port == sentPort &&
                lastValidBrake == sentBrake &&
                lastValidPower == sentPower &&
                hat == sentHat &&
                buttons == sentButtons
            ) {
                return
            }

            sentPort = port
            sentBrake = lastValidBrake
            sentPower = lastValidPower
            sentHat = hat
            sentButtons = buttons

            NativeApp.usbTrainSetInput(port, lastValidBrake, lastValidPower, hat, buttons)
        }

        private fun writeLoop() {
            val payload = ByteArray(8)
            while (active) {
                var w0: Int
                var w1: Int
                synchronized(outputLock) {
                    while (active && !hasPendingOutput) {
                        runCatching { outputLock.wait(500) }
                    }
                    if (!active) return
                    w0 = pendingWord0
                    w1 = pendingWord1
                    hasPendingOutput = false
                }
                packPayload(w0, w1, payload)
                sendControl(payload)
            }
        }

        private fun sendControl(payload: ByteArray): Int = runCatching {
            connection.controlTransfer(0x40, 0x09, 0x0301, 0x0000, payload, payload.size, 250)
        }.getOrDefault(-1)

        @Synchronized
        fun stop() {
            if (!active) return
            active = false
            synchronized(outputLock) { outputLock.notifyAll() }
            if (MainActivityRuntime.nativeReady.value && sentPort >= 0) {
                runCatching {
                    NativeApp.usbTrainSetInput(sentPort, INITIAL_BRAKE, INITIAL_POWER, INITIAL_HAT, 0)
                }
            }
            sendControl(ByteArray(8))
            runCatching { request.cancel() }
            runCatching { connection.releaseInterface(iface) }
            runCatching { connection.close() }
        }
    }

    private fun packPayload(word0: Int, word1: Int, out: ByteArray) {
        out[0] = (word0 and 0xFF).toByte()
        out[1] = ((word0 ushr 8) and 0xFF).toByte()
        out[2] = ((word0 ushr 16) and 0xFF).toByte()
        out[3] = ((word0 ushr 24) and 0xFF).toByte()
        out[4] = (word1 and 0xFF).toByte()
        out[5] = ((word1 ushr 8) and 0xFF).toByte()
        out[6] = ((word1 ushr 16) and 0xFF).toByte()
        out[7] = ((word1 ushr 24) and 0xFF).toByte()
    }
}
