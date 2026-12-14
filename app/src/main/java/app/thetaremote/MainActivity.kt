package app.thetaremote

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity(), Theta.WifiListener {

    private val client get() = Theta.client
    private val main = Handler(Looper.getMainLooper())

    private lateinit var status: TextView
    private lateinit var camInfo: TextView
    // Swapped on rotation while the preview thread keeps posting frames to it.
    @Volatile private lateinit var preview: PanoramaView
    private lateinit var viewHint: TextView
    private lateinit var recIndicator: TextView
    private lateinit var modeGroup: RadioGroup
    private lateinit var modePhoto: RadioButton
    private lateinit var modeVideo: RadioButton
    private lateinit var shutter: Button
    private lateinit var btnConnect: Button
    private lateinit var btnGallery: Button

    private var busy = false
    /** A connect was requested while another camera command was running; run it afterwards. */
    private var pendingConnect = false
    private var videoMode = false
    private var recording = false
    private var recStart = 0L
    private var resumed = false
    private var ignoreModeChange = false

    // Live preview runs on its own thread; bumping the generation stops it.
    @Volatile private var previewGen = 0
    private var previewActive = false
    @Volatile private var previewStream: ThetaStream? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupViews()

        Theta.wifiListener = this
        showWifiHint()
        Theta.startWifi(this)
        if (Theta.wifiNetwork != null) connect()
        updateUi()
    }

    /**
     * Rotation is handled here instead of recreating the activity, so the camera
     * connection and recording state survive. The layout is swapped
     * (layout-land) and the visible state carried over.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val statusText = status.text
        val camText = camInfo.text
        val recText = recIndicator.text
        val flat = preview.flat
        // The live stream keeps running (the THETA S allows only one at a time and
        // refuses a quick reopen); only the view it draws into is replaced.
        preview.onPause()

        setupViews()

        status.text = statusText
        camInfo.text = camText
        recIndicator.text = recText
        preview.setFlat(flat)
        updateViewHint(flat)
        ignoreModeChange = true
        modeGroup.check(if (videoMode) R.id.modeVideo else R.id.modePhoto)
        ignoreModeChange = false
        updateUi()
        if (resumed) preview.onResume()
    }

    private fun setupViews() {
        setContentView(R.layout.activity_main)
        findViewById<View>(R.id.root).padForSystemBars()

        status = findViewById(R.id.status)
        camInfo = findViewById(R.id.camInfo)
        camInfo.setOnClickListener { showCameraSettings() }
        preview = findViewById(R.id.preview)
        viewHint = findViewById(R.id.viewHint)
        preview.onModeChanged = { flat -> updateViewHint(flat) }
        recIndicator = findViewById(R.id.recIndicator)
        modeGroup = findViewById(R.id.modeGroup)
        modePhoto = findViewById(R.id.modePhoto)
        modeVideo = findViewById(R.id.modeVideo)
        shutter = findViewById(R.id.shutter)
        btnConnect = findViewById(R.id.btnConnect)
        btnGallery = findViewById(R.id.btnGallery)

        findViewById<Button>(R.id.btnWifi).setOnClickListener { showWifiDialog() }
        btnConnect.setOnClickListener {
            if (Theta.wifiNetwork == null) {
                setStatus("Suche Kamera-WLAN …")
                Theta.restartWifi(this)
            } else {
                connect()
            }
        }
        btnGallery.setOnClickListener { startActivity(Intent(this, GalleryActivity::class.java)) }
        shutter.setOnClickListener { onShutter() }
        modeGroup.setOnCheckedChangeListener { _, id ->
            val video = id == R.id.modeVideo
            if (!ignoreModeChange && video != videoMode) changeMode(video)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        preview.onResume()
        if (client.connected && !videoMode) startPreview()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        stopPreview()
        preview.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        if (Theta.wifiListener === this) Theta.wifiListener = null
        if (isFinishing) {
            Theta.commands.execute { client.disconnect() }
            Theta.stopWifi(this)
        }
    }

    // --------------------------------------------------------------- Wi-Fi

    override fun onWifiAvailable() {
        main.post { if (!isDestroyed) connect() }
    }

    override fun onWifiLost() {
        main.post {
            if (isDestroyed) return@post
            stopPreview()
            setRecording(false)
            camInfo.text = "Keine Kamera verbunden"
            setStatus("Kamera-WLAN getrennt. Kamera an? Dann „Verbinden“ drücken.")
            updateUi()
        }
    }

    override fun onWifiUnavailable() {
        main.post {
            if (isDestroyed) return@post
            setStatus("Kamera-WLAN „${Theta.savedSsid(this)}“ nicht gefunden.\nKamera einschalten, WLAN-Taste drücken, dann „Verbinden“.")
        }
    }

    private fun showWifiHint() {
        val ssid = Theta.savedSsid(this)
        setStatus(
            if (ssid != null) "Verbinde mit „$ssid“ …"
            else "Verbinde das Handy mit dem WLAN „THETA…“ (Passwort: Ziffern im Namen) – oder tippe auf „WLAN“ und trage den Namen ein, dann verbindet sich die App selbst."
        )
    }

    /** Lets the user enter/confirm the camera network name so the app can connect on its own. */
    private fun showWifiDialog(prefill: String? = null, afterConnect: Boolean = false) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
            hint = "THETAXS00123456.OSC"
            setText(prefill ?: Theta.savedSsid(this@MainActivity) ?: "")
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        val message = if (afterConnect) {
            "Soll sich die App künftig selbst mit der Kamera verbinden? Android hält die Verbindung dann, " +
                "auch wenn ein anderes WLAN in Reichweite ist. Android fragt dafür einmal nach.\n\nNetzwerkname der Kamera:"
        } else {
            "Netzwerkname der Kamera (steht unten auf der Kamera bzw. in den WLAN-Einstellungen). " +
                "Das Passwort ermittelt die App selbst aus den Ziffern."
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Kamera-WLAN")
            .setMessage(message)
            .setView(box)
            .setPositiveButton("Speichern", null)
            .setNeutralButton("Android-WLAN") { _, _ -> startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
            .setNegativeButton(if (afterConnect) "Nein" else "Automatik aus") { _, _ ->
                if (!afterConnect && Theta.savedSsid(this) != null) {
                    Theta.saveSsid(this, null)
                    Theta.restartWifi(this)
                    showWifiHint()
                } else if (afterConnect) {
                    Theta.saveSsid(this, "")
                }
            }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val ssid = input.text.toString().trim()
                if (!Theta.isValidSsid(ssid)) {
                    input.error = "Name muss auf die Ziffern der Seriennummer enden, z. B. THETAXS00123456.OSC"
                    return@setOnClickListener
                }
                dialog.dismiss()
                val changed = ssid != Theta.savedSsid(this)
                Theta.saveSsid(this, ssid)
                // Already talking to the camera: switch to the dedicated request on the next start
                // instead of dropping the working connection now.
                if (changed && !client.connected) {
                    stopPreview()
                    showWifiHint()
                    Theta.restartWifi(this)
                } else {
                    Toast.makeText(this, "Gespeichert – ab dem nächsten Start verbindet sich die App selbst", Toast.LENGTH_LONG).show()
                }
            }
        }
        dialog.show()
    }

    // ------------------------------------------------------ Camera settings

    private fun showCameraSettings() {
        if (!client.connected) {
            Toast.makeText(this, "Erst mit der Kamera verbinden", Toast.LENGTH_SHORT).show()
            return
        }
        if (busy) return
        runCamera(
            "Lese Kamera-Einstellungen …",
            work = { client.getPowerSettings() to runCatching { client.powerState() }.getOrNull() },
            done = { (current, power) ->
                setStatus("Verbunden")
                showPowerDialog(current, power)
            },
        )
    }

    private fun delayLabel(seconds: Int): String = when {
        seconds == ThetaClient.NEVER -> "Nie"
        seconds < 0 -> "?"
        seconds % 60 == 0 -> "${seconds / 60} Min."
        else -> "$seconds s"
    }

    private fun powerLabel(power: ThetaClient.PowerState?): String = when (power?.external) {
        true -> "am Strom"
        false -> "am Akku"
        null -> "Stromversorgung unbekannt"
    }

    /**
     * The radio groups always edit the user's own settings. With the checkbox on,
     * the app overrides them with "never" while the camera is on external power.
     */
    private fun showPowerDialog(current: ThetaClient.PowerSettings, power: ThetaClient.PowerState?) {
        val n = ThetaClient.NEVER
        val pad = (20 * resources.displayMetrics.density).toInt()
        val mine = Theta.batterySettings(this)

        fun group(title: String, options: List<Int>, selected: Int): Pair<View, () -> Int> {
            val values = if (selected >= 0 && selected !in options) options + selected else options
            val box = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(pad, pad / 2, pad, 0)
            }
            box.addView(TextView(this).apply {
                text = title
                textSize = 16f
            })
            val rg = RadioGroup(this)
            val ids = values.map { v ->
                val rb = RadioButton(this).apply {
                    id = View.generateViewId()
                    text = delayLabel(v)
                }
                rg.addView(rb)
                rb.id to v
            }
            ids.firstOrNull { it.second == selected }?.let { rg.check(it.first) }
            box.addView(rg)
            return box to { ids.firstOrNull { it.first == rg.checkedRadioButtonId }?.second ?: selected }
        }

        val auto = android.widget.CheckBox(this).apply {
            text = "Am Strom nie ausschalten (automatisch)"
            isChecked = Theta.autoPower(this@MainActivity)
            setPadding(paddingLeft, pad / 2, paddingRight, pad / 2)
        }
        val autoBox = android.widget.FrameLayout(this).apply {
            setPadding(pad - 8, pad / 2, pad, 0)
            addView(auto)
        }
        val (sleepView, sleepValue) = group("Ruhezustand nach", listOf(n, 180, 300, 600), mine.sleepDelay)
        val (offView, offValue) = group("Ausschalten nach", listOf(n, 600, 1800, 3600), mine.offDelay)
        val content = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(autoBox)
            addView(TextView(this@MainActivity).apply {
                text = "Deine Einstellungen (gelten am Akku bzw. immer, wenn die Automatik aus ist):"
                setPadding(pad, pad / 2, pad, 0)
            })
            addView(sleepView)
            addView(offView)
        }
        AlertDialog.Builder(this)
            .setTitle("Kamera-Einstellungen")
            .setMessage(
                "Jetzt (${powerLabel(power)}): Ruhezustand ${delayLabel(current.sleepDelay)} · " +
                    "Ausschalten ${delayLabel(current.offDelay)}\n\n" +
                    "Die Werte werden in der Kamera gespeichert. Die Automatik greift, solange die App verbunden ist."
            )
            .setView(android.widget.ScrollView(this).apply { addView(content) })
            .setPositiveButton("Übernehmen") { _, _ ->
                Theta.setAutoPower(this, auto.isChecked)
                Theta.saveBatterySettings(this, ThetaClient.PowerSettings(sleepValue(), offValue()))
                runCamera(
                    "Speichere Kamera-Einstellungen …",
                    work = {
                        val p = runCatching { client.powerState() }.getOrNull()
                        Theta.applyPowerPolicy(applicationContext, p, force = true)
                        client.getPowerSettings() to p
                    },
                    done = { (ps, p) ->
                        setStatus("${powerLabel(p).replaceFirstChar { it.uppercase() }}: Ruhezustand ${delayLabel(ps.sleepDelay)} · Ausschalten ${delayLabel(ps.offDelay)}")
                        showCamInfo(p)
                    },
                )
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    // ----------------------------------------------------------------- UI

    private fun updateViewHint(flat: Boolean) {
        viewHint.text = if (flat) "Flach · zoomen/verschieben · Doppeltipp: 360°" else "360° · wischen/zoomen · Doppeltipp: flach"
    }

    private fun setStatus(text: String) {
        status.text = text
    }

    private fun updateUi() {
        val ok = client.connected && !busy
        shutter.isEnabled = ok
        shutter.isActivated = recording
        modePhoto.isEnabled = ok && !recording
        modeVideo.isEnabled = ok && !recording
        btnGallery.isEnabled = ok && !recording
        btnConnect.isEnabled = !busy
        recIndicator.visibility = if (recording) View.VISIBLE else View.GONE
        if (!client.connected || videoMode) preview.setBitmap(null)
        viewHint.visibility = if (client.connected && !videoMode) View.VISIBLE else View.GONE
    }

    private fun showCamInfo(power: ThetaClient.PowerState?) {
        val api = if (client.v21) "API 2.1" else "API 2.0"
        val plug = if (power?.external == true) " ⚡" else ""
        val bat = power?.level?.let { "  ·  Akku ${(it * 100).toInt()} %$plug" } ?: ""
        camInfo.text = "⚙  ${client.model.removePrefix("RICOH ")}  ·  FW ${client.firmware}  ·  $api$bat"
    }

    /**
     * Re-reads battery/power state in the background and applies the automatic
     * power settings (e.g. the cable was plugged in or pulled).
     */
    private fun refreshCamInfo() {
        Theta.commands.execute {
            val power = runCatching { client.powerState() }.getOrNull()
            val changed = runCatching { Theta.applyPowerPolicy(applicationContext, power) }.getOrNull()
            main.post {
                if (!client.connected || isDestroyed) return@post
                showCamInfo(power)
                if (changed != null && !busy) setStatus(autoPowerMessage(changed, power))
            }
        }
    }

    private fun autoPowerMessage(s: ThetaClient.PowerSettings, power: ThetaClient.PowerState?): String =
        if (power?.external == true) "Am Strom: Kamera geht nicht mehr aus"
        else "Am Akku: Ruhezustand ${delayLabel(s.sleepDelay)} · Ausschalten ${delayLabel(s.offDelay)}"

    /** Checks the power state once a minute while connected. */
    private val powerTicker = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            if (!client.connected || isDestroyed) return
            if (!busy) refreshCamInfo()
            main.postDelayed(this, 60_000)
        }
    }

    private val recTicker = object : Runnable {
        override fun run() {
            if (!recording) return
            val s = (SystemClock.elapsedRealtime() - recStart) / 1000
            recIndicator.text = String.format("● REC %02d:%02d", s / 60, s % 60)
            main.postDelayed(this, 500)
        }
    }

    private fun setRecording(on: Boolean) {
        recording = on
        main.removeCallbacks(recTicker)
        if (on) {
            recStart = SystemClock.elapsedRealtime()
            recTicker.run()
        }
    }

    /** Runs [work] on the camera thread, then [done] on the UI thread. Errors are shown in the status line. */
    private fun <T> runCamera(label: String, work: () -> T, done: (T) -> Unit, failed: () -> Unit = {}) {
        if (busy) return
        busy = true
        updateUi()
        setStatus(label)
        Theta.commands.execute {
            val result = runCatching(work)
            main.post {
                busy = false
                if (pendingConnect && !isDestroyed) {
                    pendingConnect = false
                    updateUi()
                    connect()
                    return@post
                }
                result.onSuccess {
                    done(it)
                    if (client.connected) refreshCamInfo()
                }.onFailure {
                    setStatus("Fehler: ${it.message ?: it.javaClass.simpleName}")
                    failed()
                }
                updateUi()
            }
        }
    }

    // ------------------------------------------------------------- Actions

    private data class CamState(
        val video: Boolean,
        val recording: Boolean,
        val power: ThetaClient.PowerState?,
        val powerChange: ThetaClient.PowerSettings?,
    )

    private fun connect() {
        if (busy) {
            // e.g. Wi-Fi came up again while a previous attempt is still timing out.
            pendingConnect = true
            return
        }
        stopPreview()
        runCamera(
            "Verbinde mit Kamera …",
            work = {
                try {
                    client.connect()
                } catch (e: Exception) {
                    throw ThetaException("Keine Theta gefunden. Ist das Handy mit dem THETA-WLAN verbunden? (${e.message})")
                }
                val power = runCatching { client.powerState() }.getOrNull()
                android.util.Log.i("ThetaRemote", "power state: $power")
                val change = runCatching { Theta.applyPowerPolicy(applicationContext, power) }.getOrNull()
                CamState(client.isVideoMode(), client.isRecording(), power, change)
            },
            done = { st ->
                videoMode = st.video
                ignoreModeChange = true
                modeGroup.check(if (st.video) R.id.modeVideo else R.id.modePhoto)
                ignoreModeChange = false
                setRecording(st.recording)
                showCamInfo(st.power)
                setStatus(st.powerChange?.let { "Verbunden · " + autoPowerMessage(it, st.power) } ?: "Verbunden")
                main.removeCallbacks(powerTicker)
                main.postDelayed(powerTicker, 60_000)
                if (!Theta.wifiSetupAnswered(this)) {
                    showWifiDialog(prefill = Theta.guessSsid(client.model, client.serial), afterConnect = true)
                }
                if (!videoMode) startPreview()
            },
        )
    }

    private fun changeMode(video: Boolean) {
        stopPreview()
        runCamera(
            if (video) "Wechsle zu Video …" else "Wechsle zu Foto …",
            work = { client.setVideoMode(video) },
            done = {
                videoMode = video
                setStatus(if (video) "Videomodus (keine Live-Vorschau bei Theta S/SC)" else "Fotomodus")
                if (!video) startPreview()
            },
            failed = {
                // Restore the previous selection.
                ignoreModeChange = true
                modeGroup.check(if (videoMode) R.id.modeVideo else R.id.modePhoto)
                ignoreModeChange = false
                if (!videoMode) startPreview()
            },
        )
    }

    private fun onShutter() {
        when {
            !videoMode -> {
                stopPreview()
                runCamera(
                    "Foto wird aufgenommen …",
                    work = { client.takePicture() },
                    done = { file ->
                        setStatus("Foto gespeichert: ${file.substringAfterLast('/')}")
                        Toast.makeText(this, "Foto aufgenommen", Toast.LENGTH_SHORT).show()
                        startPreview()
                    },
                    failed = { startPreview() },
                )
            }
            recording -> runCamera(
                "Video wird beendet …",
                work = { client.stopVideo() },
                done = {
                    setRecording(false)
                    setStatus("Video gespeichert")
                },
            )
            else -> runCamera(
                "Starte Video …",
                work = { client.startVideo() },
                done = {
                    setRecording(true)
                    setStatus("Aufnahme läuft – nochmal drücken zum Beenden")
                },
            )
        }
    }

    // -------------------------------------------------------- Live preview

    private fun startPreview() {
        if (previewActive || !client.connected || videoMode || !resumed) return
        previewActive = true
        val gen = ++previewGen
        Thread {
            var failures = 0
            while (previewGen == gen) {
                try {
                    val s = client.openLivePreview()
                    previewStream = s
                    s.use {
                        val reader = MjpegReader(it.input)
                        while (previewGen == gen) {
                            val frame = reader.nextFrame() ?: break
                            val bmp = BitmapFactory.decodeByteArray(frame, 0, frame.size) ?: continue
                            failures = 0
                            if (previewGen == gen) preview.setBitmap(bmp)
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.w("ThetaRemote", "live preview attempt ${failures + 1} failed", e)
                    if (previewGen != gen) break
                    // The THETA S refuses a new stream while it still considers an old one
                    // active; that usually clears within a few seconds, otherwise only a
                    // camera restart helps.
                    val blocked = e is ThetaException && e.code == "disabledCommand"
                    if (++failures >= 10) {
                        val msg = if (blocked) {
                            "Die Kamera blockiert die Live-Vorschau. Kamera kurz aus- und wieder einschalten."
                        } else {
                            "Live-Vorschau nicht verfügbar"
                        }
                        main.post { if (previewGen == gen) setStatus(msg) }
                        break
                    }
                    Thread.sleep(1000)
                }
            }
        }.apply { name = "theta-preview"; isDaemon = true }.start()
    }

    private fun stopPreview() {
        previewActive = false
        previewGen++
        val s = previewStream
        previewStream = null
        if (s != null) Thread { s.close() }.start()
    }
}
