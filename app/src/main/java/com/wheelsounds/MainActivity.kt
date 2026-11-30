package com.wheelsounds

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs

/**
 * Plays sounds from any USB/OTG input device: keyboards, numpads, gamepads, steering wheels, pedals.
 *  - Buttons/keys:     binding id "k:<keycode>"
 *  - Wheel/pedal axes: binding id "a:<axis>:+" or "a:<axis>:-" (direction away from the resting position)
 */
class MainActivity : Activity() {

    private val prefs by lazy { getSharedPreferences("bindings", MODE_PRIVATE) }
    private lateinit var pool: SoundPool
    private val soundIds = HashMap<String, Int>()      // binding -> SoundPool id
    private val streams = ArrayList<Int>()
    private var tone: ToneGenerator? = null

    private var learning = false
    private var pendingBinding: String? = null

    // Axis state, per device + axis
    private val baseline = HashMap<String, Float>()
    private val armed = HashMap<String, Boolean>()
    private val TRIGGER = 0.6f   // movement from rest needed to fire
    private val REARM = 0.3f     // must return this close to rest before firing again

    // Direct USB reading for devices Android has no driver for
    private val usb by lazy { getSystemService(USB_SERVICE) as UsbManager }
    private val readers = HashMap<String, UsbHidReader>()
    private val ACTION_PERM = "com.wheelsounds.USB_PERMISSION"
    private lateinit var raw: TextView
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> usbDevice(i)?.let { readers.remove(it.deviceName)?.stop() }
                else -> scanUsb()
            }
        }
    }

    private lateinit var status: TextView
    private lateinit var learnBtn: Button
    private lateinit var list: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        pool = SoundPool.Builder().setMaxStreams(12).setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        ).build()
        tone = try { ToneGenerator(AudioManager.STREAM_MUSIC, 80) } catch (e: Exception) { null }
        volumeControlStream = AudioManager.STREAM_MUSIC
        buildUi()
        val f = IntentFilter(ACTION_PERM).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED); addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, f, RECEIVER_NOT_EXPORTED)
        else registerReceiver(usbReceiver, f)
        scanUsb()
        prefs.all.forEach { (k, v) -> loadSound(k, Uri.parse(v as String)) }
        refreshList()
    }

    // ---------------- UI ----------------

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        status = TextView(this).apply { textSize = 22f; gravity = Gravity.CENTER; setPadding(0, 24, 0, 24) }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        learnBtn = button("Learn") { setLearning(!learning) }
        row.addView(learnBtn, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(button("Stop all") { stopAll() }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(button("Clear all") { clearAll() }, LinearLayout.LayoutParams(0, -2, 1f))
        raw = TextView(this).apply { textSize = 12f; typeface = android.graphics.Typeface.MONOSPACE }
        list = TextView(this).apply { textSize = 15f; setPadding(0, 24, 0, 0) }
        root.addView(status); root.addView(row); root.addView(raw)
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        setLearning(false)
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isFocusable = false            // keep controller input away from on-screen buttons
        setOnClickListener { onClick() }
    }

    private fun setLearning(on: Boolean) {
        learning = on
        pendingBinding = null
        learnBtn.text = if (on) "Learning: ON" else "Learn"
        status.text = if (on) "Press a button or move the wheel/pedal you want to assign"
                      else "Play mode — press any button, turn the wheel or press a pedal"
    }

    private fun refreshList() {
        val sb = StringBuilder("Assigned sounds:\n")
        if (prefs.all.isEmpty()) sb.append("(none yet — unassigned inputs play a beep)\n")
        prefs.all.toSortedMap().forEach { (k, v) -> sb.append("• ${label(k)}  →  ${fileName(Uri.parse(v as String))}\n") }
        list.text = sb
    }

    private fun label(b: String): String {
        val p = b.split(":")
        return when (p[0]) {
            "k" -> KeyEvent.keyCodeToString(p[1].toInt()).removePrefix("KEYCODE_")
            "u" -> "USB byte ${p[3]} " + (if (p[4].startsWith("b")) "bit ${p[4].drop(1)}" else p[4])
            "a" -> MotionEvent.axisToString(p[1].toInt()).removePrefix("AXIS_") + " " + p[2]
            else -> b
        }
    }

    private fun fileName(uri: Uri): String = uri.lastPathSegment?.substringAfterLast('/') ?: uri.toString()

    // ---------------- Input ----------------

    private fun isExternal(e: KeyEvent): Boolean {
        val d = e.device ?: return false
        if (d.isVirtual) return false
        if (Build.VERSION.SDK_INT >= 29) return d.isExternal
        val s = e.source
        return s and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
               s and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK ||
               s and InputDevice.SOURCE_KEYBOARD == InputDevice.SOURCE_KEYBOARD
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        // Let the phone's own Back/volume buttons behave normally.
        if (!isExternal(e)) return super.dispatchKeyEvent(e)
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) trigger("k:${e.keyCode}")
        return true   // swallow so the system doesn't react (volume, search, back, etc.)
    }

    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        val joy = e.source and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK
        if (!joy || e.action != MotionEvent.ACTION_MOVE) return super.dispatchGenericMotionEvent(e)
        val dev = e.device ?: return true
        for (range in dev.motionRanges) {
            if (range.source and InputDevice.SOURCE_JOYSTICK == 0) continue
            val axis = range.axis
            val key = "${e.deviceId}:$axis"
            val v = e.getAxisValue(axis)
            val rest = baseline.getOrPut(key) { v }  // first reading = resting position (pedals rest at -1 or 0)
            val delta = v - rest
            if (abs(delta) < REARM) { armed[key] = true; continue }
            if (abs(delta) >= TRIGGER && armed[key] != false) {
                armed[key] = false
                trigger("a:$axis:" + if (delta > 0) "+" else "-")
            }
        }
        return true
    }

    private fun trigger(binding: String) {
        if (learning) {
            if (pendingBinding != null) return
            pendingBinding = binding
            status.text = "Choose a sound for ${label(binding)}"
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "audio/*"
            }, 1)
            return
        }
        status.text = label(binding)
        val id = soundIds[binding]
        if (id != null) {
            val s = pool.play(id, 1f, 1f, 1, 0, 1f)
            if (s != 0) { streams.add(s); if (streams.size > 50) streams.removeAt(0) }
        } else {
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
        }
    }

    // ---------------- Sounds ----------------

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val b = pendingBinding
        val uri = data?.data
        if (requestCode == 1 && resultCode == RESULT_OK && b != null && uri != null) {
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            prefs.edit().putString(b, uri.toString()).apply()
            loadSound(b, uri)
            refreshList()
            status.text = "Saved ${label(b)}. Press another input to assign, or tap Learning to finish."
        } else {
            status.text = "Cancelled. Press another input to assign."
        }
        pendingBinding = null
        readers.values.forEach { it.resetBaseline() }
        baseline.clear()   // re-read resting positions after returning from the file picker
    }

    private fun loadSound(binding: String, uri: Uri) {
        soundIds.remove(binding)?.let { pool.unload(it) }
        try {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { fd ->
                soundIds[binding] = pool.load(fd, 1)
            }
        } catch (e: Exception) {
            status.text = "Can't open sound for ${label(binding)}"
        }
    }

    private fun stopAll() { streams.forEach { pool.stop(it) }; streams.clear() }

    private fun clearAll() {
        prefs.edit().clear().apply()
        soundIds.values.forEach { pool.unload(it) }
        soundIds.clear()
        refreshList()
    }

    // ---------------- Direct USB ----------------

    @Suppress("DEPRECATION")
    private fun usbDevice(i: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else i.getParcelableExtra(UsbManager.EXTRA_DEVICE)

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); scanUsb() }

    /** True if Android already turned this USB device into a working gamepad/joystick. */
    private fun androidHandles(d: UsbDevice): Boolean = InputDevice.getDeviceIds().any { id ->
        val i = InputDevice.getDevice(id) ?: return@any false
        i.vendorId == d.vendorId && i.productId == d.productId &&
            (i.sources and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK ||
             i.sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
             i.sources and InputDevice.SOURCE_KEYBOARD == InputDevice.SOURCE_KEYBOARD)
    }

    private fun scanUsb() {
        for (d in usb.deviceList.values) {
            if (readers.containsKey(d.deviceName)) continue
            if (UsbHidReader.findInterruptIn(d) == null) continue
            val logitech = d.vendorId == 0x046D   // Logitech wheels often show up but send nothing
            if (!logitech && androidHandles(d)) continue
            if (!usb.hasPermission(d)) {
                val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_PERM).setPackage(packageName), flags)
                usb.requestPermission(d, pi)
                continue
            }
            val r = UsbHidReader(usb, d,
                onTrigger = { b -> runOnUiThread { trigger(b) } },
                onRaw = { s -> runOnUiThread { raw.text = "USB: $s" } })
            if (r.start()) {
                readers[d.deviceName] = r
                status.text = "USB device connected: ${d.productName ?: d.deviceName}. Keep wheel centered, pedals released."
            } else {
                status.text = "Couldn't open USB device ${d.productName ?: d.deviceName}"
            }
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        readers.values.forEach { it.stop() }
        pool.release(); tone?.release(); super.onDestroy() }
}
