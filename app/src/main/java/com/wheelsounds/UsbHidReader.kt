package com.wheelsounds

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import kotlin.math.abs

/**
 * Reads raw HID reports straight from a USB device for wheels/controllers Android has no driver for.
 * It reads the device's HID report descriptor to learn exactly which bits are buttons, axes and hats.
 * Binding ids:  "h:<vid>:<pid>:b<N>"  button N,  "h:<vid>:<pid>:x<usage>:+|-"  axis,  "h:<vid>:<pid>:hat:U|R|D|L".
 * If the descriptor can't be read, a guessing fallback is used (ids starting with "u:").
 */
class UsbHidReader(
    private val manager: UsbManager,
    val device: UsbDevice,
    private val onTrigger: (String) -> Unit,
    private val onRaw: (String) -> Unit,
    private val onInfo: (String) -> Unit,
) {
    @Volatile private var running = false
    @Volatile private var resetFlag = false
    private var conn: UsbDeviceConnection? = null
    private var iface: UsbInterface? = null
    private var thread: Thread? = null
    private var count = 0
    private var ifaceId = 0

    private val prefix = "u:${device.vendorId}:${device.productId}"
    private val hprefix = "h:${device.vendorId}:${device.productId}"

    // --- descriptor-based state ---
    @Volatile private var hid: List<HidDescriptor.Field> = emptyList()
    private var usesIds = false
    private val rest = HashMap<Int, Int>()
    private val prevV = HashMap<Int, Int>()
    private val armed = HashMap<Int, Boolean>()
    private val hatPrev = HashMap<Int, Int>()

    // --- legacy guessing state ---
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

    /** Treat the current wheel/pedal positions as the resting position. */
    fun resetBaseline() { resetFlag = true }

    private fun loadDescriptor(c: UsbDeviceConnection) {
        val buf = ByteArray(2048)
        val n = c.controlTransfer(0x81, 0x06, 0x2200, ifaceId, buf, buf.size, 1000)
        if (n <= 0) { onInfo("Descritor HID: não foi possível ler (modo de adivinhação)"); return }
        val d = buf.copyOf(n)
        val p = HidDescriptor.parse(d)
        usesIds = p.usesIds
        hid = p.fields
        val buttons = p.fields.filter { it.kind == HidDescriptor.BUTTON }.map { it.usage }
        val axes = p.fields.filter { it.kind == HidDescriptor.AXIS }.map { axisName(it.usage) }
        val hats = p.fields.count { it.kind == HidDescriptor.HAT }
        onInfo("Descritor HID ($n bytes): ${buttons.size} botões $buttons; eixos $axes; direcionais $hats\n" +
            "Hex: " + d.joinToString("") { "%02X".format(it) })
    }

    private fun loop(c: UsbDeviceConnection, ep: UsbEndpoint) {
        loadDescriptor(c)
        val buf = ByteArray(maxOf(ep.maxPacketSize, 64))
        while (running) {
            val n = c.bulkTransfer(ep, buf, buf.size, 50)
            if (n > 0) { handle(buf.copyOf(n)); continue }
            // Fallback: poll the report with a HID GET_REPORT control request.
            val m = c.controlTransfer(0xA1, 0x01, 0x0100, ifaceId, buf, buf.size, 50)
            if (m > 0) handle(buf.copyOf(m))
            try { Thread.sleep(8) } catch (_: InterruptedException) {}
        }
    }

    private fun handle(r: ByteArray) {
        if (resetFlag) {
            resetFlag = false
            rest.clear(); prevV.clear(); armed.clear(); hatPrev.clear(); baseline = null
        }
        count++
        onRaw("#$count " + r.joinToString(" ") { "%02X".format(it) })
        if (hid.isNotEmpty()) processHid(r) else process(r)
    }

    // ---------------- descriptor-based decoding ----------------

    private fun valueOf(r: ByteArray, f: HidDescriptor.Field, startBits: Int): Int? {
        var v = 0L
        for (b in 0 until f.bitSize) {
            val bit = startBits + f.bitOffset + b
            val byteIdx = bit / 8
            if (byteIdx >= r.size) return null
            if (((r[byteIdx].toInt() shr (bit % 8)) and 1) == 1) v = v or (1L shl b)
        }
        return if (f.min < 0 && f.bitSize in 1..31 && ((v shr (f.bitSize - 1)) and 1L) == 1L)
            (v - (1L shl f.bitSize)).toInt() else v.toInt()
    }

    private fun hatMask(i: Int): Int = when (i) {
        0 -> 1
        1 -> 1 or 2
        2 -> 2
        3 -> 2 or 4
        4 -> 4
        5 -> 4 or 8
        6 -> 8
        7 -> 8 or 1
        else -> 0
    }

    private fun processHid(r: ByteArray) {
        if (r.isEmpty()) return
        val startBits = if (usesIds) 8 else 0
        val id = if (usesIds) r[0].toInt() and 0xFF else 0
        for ((idx, f) in hid.withIndex()) {
            if (f.reportId != id) continue
            val v = valueOf(r, f, startBits) ?: continue
            val prev = prevV[idx]
            prevV[idx] = v
            when (f.kind) {
                HidDescriptor.BUTTON -> {
                    if (prev != null && prev == 0 && v != 0) onTrigger("$hprefix:b${f.usage}")
                }
                HidDescriptor.HAT -> {
                    val neutral = v < f.min || v > f.max
                    val comps = if (neutral) 0 else hatMask(v - f.min)
                    val before = hatPrev[idx] ?: 0
                    val newly = comps and before.inv()
                    hatPrev[idx] = comps
                    if ((newly and 1) != 0) onTrigger("$hprefix:hat:U")
                    if ((newly and 2) != 0) onTrigger("$hprefix:hat:R")
                    if ((newly and 4) != 0) onTrigger("$hprefix:hat:D")
                    if ((newly and 8) != 0) onTrigger("$hprefix:hat:L")
                }
                HidDescriptor.AXIS -> {
                    val range = (f.max - f.min).toFloat()
                    if (range > 0f) {
                        val base = rest.getOrPut(idx) { v }
                        val d = v - base
                        val ad = abs(d).toFloat()
                        if (ad < range * 0.12f) armed[idx] = true
                        else if (ad >= range * 0.25f && armed[idx] != false) {
                            armed[idx] = false
                            onTrigger("$hprefix:x${f.usage}:" + if (d > 0) "+" else "-")
                        }
                    }
                }
            }
        }
    }

    // ---------------- legacy guessing decoder (only if the descriptor is unreadable) ----------------

    private fun process(r: ByteArray) {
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
            if (abs(v - p) > 200 && seen.size > 6) noisy.add(i)
            if (i in noisy) continue

            val b = base[i].toInt() and 0xFF
            if (seen.size > 6) {
                val d = v - b
                if (abs(d) < 30) axisArmed[i] = true
                else if (abs(d) > 100 && axisArmed[i] != false) {
                    axisArmed[i] = false
                    onTrigger("$prefix:$i:" + if (d > 0) "+" else "-")
                }
            } else {
                for (bit in 0..7) {
                    val now = (v shr bit) and 1
                    val before = (p shr bit) and 1
                    val restBit = (b shr bit) and 1
                    if (now != before && now != restBit) onTrigger("$prefix:$i:b$bit")
                }
            }
        }
        last = r.copyOf()
    }

    companion object {
        fun axisName(u: Int): String = when (u) {
            0x30 -> "X"; 0x31 -> "Y"; 0x32 -> "Z"; 0x33 -> "Rx"; 0x34 -> "Ry"
            0x35 -> "Rz"; 0x36 -> "Slider"; 0x37 -> "Dial"; 0x38 -> "Wheel"
            else -> "?"
        }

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
