package com.wheelsounds

import android.app.Activity
import android.app.AlertDialog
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
    private lateinit var rawBtn: Button
    private var forceRaw = false
    private var lastRaw = 0L
    private var hidInfo = ""
    private lateinit var devs: TextView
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
    private lateinit var list: LinearLayout

    /** Built-in starter library: file name in res/raw -> display name. */
    private val library = listOf(
        "buzina" to "Buzina", "buzina_dupla" to "Buzina dupla", "partida" to "Partida do motor",
        "aceleracao" to "Aceleração", "troca_de_marcha" to "Troca de marcha", "derrapagem" to "Derrapagem",
        "freada" to "Freada", "turbo" to "Turbo (válvula)", "batida" to "Batida", "sirene" to "Sirene",
        "seta" to "Seta (pisca)",
    )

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
        // Old guessed USB bindings are obsolete now that the HID descriptor is read: drop them once.
        val st = getSharedPreferences("settings", MODE_PRIVATE)
        if (!st.getBoolean("hid_v2", false)) {
            prefs.all.keys.filter { it.startsWith("u:") }.forEach { prefs.edit().remove(it).apply() }
            st.edit().putBoolean("hid_v2", true).apply()
        }
        prefs.all.forEach { (k, v) -> loadSound(k, v as String) }
        refreshList()
    }

    // ---------------- UI ----------------

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        status = TextView(this).apply { textSize = 22f; gravity = Gravity.CENTER; setPadding(0, 24, 0, 24) }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        learnBtn = button("Aprender") { setLearning(!learning) }
        row.addView(learnBtn, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(button("Parar sons") { stopAll() }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(button("Apagar tudo") {
            AlertDialog.Builder(this).setMessage("Apagar todos os comandos memorizados?")
                .setPositiveButton("Apagar") { _, _ -> clearAll() }.setNegativeButton("Cancelar", null).show()
        }, LinearLayout.LayoutParams(0, -2, 1f))
        devs = TextView(this).apply { textSize = 12f; typeface = android.graphics.Typeface.MONOSPACE }
        raw = TextView(this).apply { textSize = 12f; typeface = android.graphics.Typeface.MONOSPACE }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 24, 0, 0) }
        rawBtn = button("USB direto: DESLIGADO") {
            forceRaw = !forceRaw
            rawBtn.text = if (forceRaw) "USB direto: LIGADO" else "USB direto: DESLIGADO"
            if (forceRaw) scanUsb() else {
                readers.values.forEach { it.stop() }; readers.clear()
                status.text = "Desconecte e reconecte o volante para voltar ao modo normal."
            }
        }
        root.addView(status); root.addView(row); root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(rawBtn, LinearLayout.LayoutParams(0, -2, 1f))
            addView(button("Recalibrar") {
                readers.values.forEach { it.resetBaseline() }
                status.text = "Recalibrado: a posição atual do volante e pedais é o repouso."
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }); root.addView(raw); root.addView(devs)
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
        learnBtn.text = if (on) "Aprendendo: LIGADO" else "Aprender"
        status.text = if (on) "Aperte um botão, gire o volante ou pise no pedal que quer configurar"
                      else "Modo de jogo — aperte botões, gire o volante ou pise nos pedais"
    }

    private fun refreshList() {
        list.removeAllViews()
        list.addView(TextView(this).apply {
            textSize = 18f; setPadding(0, 0, 0, 12)
            text = if (prefs.all.isEmpty()) "Nenhum comando memorizado ainda.\nToque em Aprender para começar. Comandos sem som tocam um bipe."
                   else "Comandos memorizados (${prefs.all.size}):"
        })
        prefs.all.toSortedMap().forEach { (b, v) ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(this).apply { textSize = 16f; text = "${label(b)}  →  ${soundName(v as String)}" },
                LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(button("▶") { soundIds[b]?.let { id -> streams.add(pool.play(id, 1f, 1f, 1, 0, 1f)) } })
            row.addView(button("Trocar") { pendingBinding = b; chooseSound(b) })
            row.addView(button("✕") {
                prefs.edit().remove(b).apply(); soundIds.remove(b)?.let { pool.unload(it) }; refreshList()
            })
            list.addView(row)
        }
    }

    private fun soundName(v: String): String =
        if (v.startsWith("res:")) library.firstOrNull { it.first == v.removePrefix("res:") }?.second ?: v
        else fileName(Uri.parse(v))

    /** Ask which sound to use: one from the built-in library or a file from the phone. */
    private fun chooseSound(b: String) {
        status.text = "Escolha um som para ${label(b)}"
        val items = library.map { it.second } + "📁 Escolher arquivo do celular…"
        AlertDialog.Builder(this).setTitle("Som para ${label(b)}")
            .setItems(items.toTypedArray()) { _, i ->
                if (i < library.size) saveBinding(b, "res:" + library[i].first)
                else startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "audio/*"
                }, 1)
            }
            .setOnCancelListener { pendingBinding = null; status.text = "Cancelado." }
            .show()
    }

    private fun saveBinding(b: String, value: String) {
        prefs.edit().putString(b, value).apply()
        loadSound(b, value)
        refreshList()
        pendingBinding = null
        readers.values.forEach { it.resetBaseline() }
        baseline.clear()
        status.text = if (learning) "Salvo: ${label(b)} → ${soundName(value)}. Configure outro ou toque em Aprendendo para terminar."
                      else "Salvo: ${label(b)} → ${soundName(value)}"
    }

    private fun label(b: String): String {
        val p = b.split(":")
        return when (p[0]) {
            "k" -> KeyEvent.keyCodeToString(p[1].toInt()).removePrefix("KEYCODE_")
            "h" -> when {
                p[3].startsWith("b") -> "Botão ${p[3].drop(1)}"
                p[3] == "hat" -> "Direcional " + when (p[4]) { "U" -> "cima"; "R" -> "direita"; "D" -> "baixo"; else -> "esquerda" }
                else -> "Eixo ${UsbHidReader.axisName(p[3].drop(1).toInt())} ${if (p[4] == "+") "+" else "−"}"
            }
            "u" -> if (p[4].startsWith("b")) "USB botão ${p[3]}.${p[4].drop(1)}" else "USB eixo ${p[3]} ${p[4]}"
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
        if (e.action == KeyEvent.ACTION_DOWN)
            raw.text = "Android: ${KeyEvent.keyCodeToString(e.keyCode)} (dispositivo ${e.deviceId}, externo=${isExternal(e)})"
        // Let the phone's own Back/volume buttons behave normally.
        if (!isExternal(e)) return super.dispatchKeyEvent(e)
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) trigger("k:${e.keyCode}")
        return true   // swallow so the system doesn't react (volume, search, back, etc.)
    }

    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.source and (InputDevice.SOURCE_MOUSE or InputDevice.SOURCE_TOUCHSCREEN) == 0)
            raw.text = "Android: evento de movimento (fonte=0x${e.source.toString(16)})"
        val joy = e.source and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK
        if (!joy || e.action != MotionEvent.ACTION_MOVE) return super.dispatchGenericMotionEvent(e)
        val dev = e.device ?: return true
        raw.text = "Android: movimento de eixo em ${dev.name}"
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
            chooseSound(binding)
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
            saveBinding(b, uri.toString())
        } else {
            pendingBinding = null
            status.text = "Cancelado."
        }
    }

    private fun loadSound(binding: String, value: String) {
        soundIds.remove(binding)?.let { pool.unload(it) }
        try {
            if (value.startsWith("res:")) {
                val id = resources.getIdentifier(value.removePrefix("res:"), "raw", packageName)
                if (id != 0) soundIds[binding] = pool.load(this, id, 1)
            } else {
                contentResolver.openAssetFileDescriptor(Uri.parse(value), "r")?.use { fd ->
                    soundIds[binding] = pool.load(fd, 1)
                }
            }
        } catch (e: Exception) {
            status.text = "Não foi possível abrir o som de ${label(binding)}"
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

    private fun deviceSummary(): String = "Dispositivos de entrada vistos pelo Android:\n" +
        InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it) }.filter { !it.isVirtual }
            .joinToString("\n") { "• ${it.name} [${it.vendorId.toString(16)}:${it.productId.toString(16)}] fontes=0x${it.sources.toString(16)}" } +
        "\nDispositivos USB: " + usb.deviceList.values.joinToString { "${it.productName} [${it.vendorId.toString(16)}:${it.productId.toString(16)}]" }

    override fun onResume() { super.onResume(); scanUsb() }

    private fun scanUsb() {
        devs.text = deviceSummary() + hidInfo
        for (d in usb.deviceList.values) {
            if (readers.containsKey(d.deviceName)) continue
            if (UsbHidReader.findInterruptIn(d) == null) continue
            if (!forceRaw && androidHandles(d)) {
                status.text = "Volante reconhecido pelo Android: ${d.productName ?: d.deviceName}. Aperte um botão."
                continue
            }
            if (!usb.hasPermission(d)) {
                val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_PERM).setPackage(packageName), flags)
                usb.requestPermission(d, pi)
                continue
            }
            val r = UsbHidReader(usb, d,
                onTrigger = { b -> runOnUiThread { trigger(b) } },
                onRaw = { s ->
                    val now = System.currentTimeMillis()
                    if (now - lastRaw > 150) { lastRaw = now; runOnUiThread { raw.text = "USB: $s" } }
                },
                onInfo = { s -> runOnUiThread { hidInfo = "\n" + s; devs.text = deviceSummary() + hidInfo } })
            if (r.start()) {
                readers[d.deviceName] = r
                status.text = "Volante USB conectado: ${d.productName ?: d.deviceName}. Deixe o volante centralizado e os pedais soltos."
            } else {
                status.text = "Não foi possível abrir ${d.productName ?: d.deviceName}"
            }
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        readers.values.forEach { it.stop() }
        pool.release(); tone?.release(); super.onDestroy() }
}
