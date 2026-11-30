package com.wheelsounds

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import kotlin.math.abs

/**
 * Reads raw HID reports straight from a USB device, for wheels/controllers that Android
 * has no driver for (e.g. Logitech Formula Vibration Feedback). It learns the report layout
 * on the fly:
 *  - bytes that only take a few values are treated as button bits  -> "u:<vid>:<pid>:<byte>:b<bit>"
 *  - bytes that sweep through many values are axes (wheel/pedals)  -> "u:<vid>:<pid>:<byte>:+" / "-"
 */
class UsbHidReader(
    private val manager: UsbManager,
    val device: UsbDevice,
    private val onTrigger: (String) -> Unit,
    private val onRaw: (String) -> Unit,
) {
    @Volatile private var running = false
    private var conn: UsbDeviceConnection? = null
    private var iface: UsbInterface? = null
    private var thread: Thread? = null

    private val prefix = "u:${device.vendorId}:${device.productId}"
    private var count = 0
    private var ifaceId = 0
    private var baseline: ByteArray? = null
    private var last: ByteArray? = null
    private val distinct = HashMap<Int, MutableSet<Int>>()
    private val noisy = HashSet<Int>()
    private val axisArmed = HashMap<Int, Boolean>()

    fun start(): Boolean {
        val (i, ep) = findInterruptIn(device) ?: return false
        val c = manager.openDevice(device) ?: return false
        if (!c.claimInterface(i, true)) { c.close(); return false }
        conn = c; iface = i; ifaceId = i.id; running = true
        thread = Thread({ loop(c, ep) }, "usb-hid").apply { isDaemon = true; start() }
        return true
    }

    fun stop() {
        running = false
        try { iface?.let { conn?.releaseInterface(it) } } catch (_: Exception) {}
        try { conn?.close() } catch (_: Exception) {}
        conn = null
    }

    /** Forget resting positions (call after the user had to let go of the wheel/pedals). */
    fun resetBaseline() { baseline = null }

    private fun loop(c: UsbDeviceConnection, ep: UsbEndpoint) {
        val buf = ByteArray(maxOf(ep.maxPacketSize, 8))
        while (running) {
            val n = c.bulkTransfer(ep, buf, buf.size, 50)
            if (n > 0) { process(buf.copyOf(n)); continue }
            // Fallback: poll the report with a HID GET_REPORT control request.
            val m = c.controlTransfer(0xA1, 0x01, 0x0100, ifaceId, buf, buf.size, 50)
            if (m > 0) process(buf.copyOf(m))
            try { Thread.sleep(8) } catch (_: InterruptedException) {}
        }
    }

    private fun process(r: ByteArray) {
        count++
        onRaw("#$count " + r.joinToString(" ") { "%02X".format(it) })
        val base = baseline
        if (base == null || base.size != r.size) { baseline = r.copyOf(); last = r.copyOf(); return }
        val prev = last ?: r
        if (r.contentEquals(prev)) return

        for (i in r.indices) {
            val v = r[i].toInt() and 0xFF
            val p = prev[i].toInt() and 0xFF
            if (v == p) continue
            val seen = distinct.getOrPut(i) { HashSet() }
            seen.add(v)
            // Low byte of a 16-bit axis jumps across the whole range: ignore it.
            if (abs(v - p) > 200 && seen.size > 6) noisy.add(i)
            if (i in noisy) continue

            val b = base[i].toInt() and 0xFF
            if (seen.size > 6) {
                // Axis: fire when moved > ~40% of the range away from rest, re-arm near rest.
                val d = v - b
                if (abs(d) < 30) axisArmed[i] = true
                else if (abs(d) > 100 && axisArmed[i] != false) {
                    axisArmed[i] = false
                    onTrigger("$prefix:$i:" + if (d > 0) "+" else "-")
                }
            } else {
                // Buttons: fire for each bit that just left its resting state.
                for (bit in 0..7) {
                    val now = (v shr bit) and 1
                    val before = (p shr bit) and 1
                    val rest = (b shr bit) and 1
                    if (now != before && now != rest) onTrigger("$prefix:$i:b$bit")
                }
            }
        }
        last = r.copyOf()
    }

    companion object {
        fun findInterruptIn(d: UsbDevice): Pair<UsbInterface, UsbEndpoint>? {
            for (k in 0 until d.interfaceCount) {
                val i = d.getInterface(k)
                if (i.interfaceClass != UsbConstants.USB_CLASS_HID) continue
                for (e in 0 until i.endpointCount) {
                    val ep = i.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_INT && ep.direction == UsbConstants.USB_DIR_IN)
                        return i to ep
                }
            }
            return null
        }
    }
}
