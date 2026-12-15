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
    private var exposure: ThetaClient.Exposure? = null
    private var exposureSupport: ThetaClient.ExposureSupport? = null
    private lateinit var exposureBar: View
    private lateinit var btnEv: Button
    private lateinit var btnWb: Button
    private lateinit var btnFilter: Button
    private lateinit var btnProgram: Button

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
        exposureBar = findViewById(R.id.exposureBar)
        btnEv = findViewById(R.id.btnEv)
        btnWb = findViewById(R.id.btnWb)
        btnFilter = findViewById(R.id.btnFilter)
        btnProgram = findViewById(R.id.btnProgram)
        btnEv.setOnClickListener { pickCompensation() }
        btnWb.setOnClickListener { pickWhiteBalance() }
        btnFilter.setOnClickListener { pickFilter() }
        btnProgram.setOnClickListener { showProgramDialog() }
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
        android.util.Log.i("ThetaRemote", "camera wifi lost")
        main.post {
            if (isDestroyed) return@post
            stopPreview()
            setRecording(false)
            camInfo.text = "Keine Kamera verbunden"
            if (Theta.passwordChangePending) {
                // The camera now uses the new password: ask Android for the network with it.
                Theta.passwordChangePending = false
                Theta.restartWifi(this)
                setStatus("Kamera-WLAN aus. Jetzt WLAN-Taste wieder drücken – die App verbindet sich mit dem neuen Passwort.")
            } else {
                setStatus("Kamera-WLAN getrennt. Kamera an? Dann „Verbinden“ drücken.")
            }
            updateUi()
        }
    }

    override fun onWifiUnavailable() {
        main.post {
            if (isDestroyed) return@post
            setStatus(
                "Kamera-WLAN „${Theta.savedSsid(this)}“ nicht gefunden.\nKamera einschalten, WLAN-Taste drücken, dann „Verbinden“. " +
                    "Stimmt das Passwort nicht, unter „WLAN“ eintragen."
            )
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
        val pwInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSingleLine()
            hint = "Passwort – leer = Werkspasswort"
            Theta.savedSsid(this@MainActivity)
                ?.takeIf { Theta.hasCustomPassword(this@MainActivity, it) }
                ?.let { setText(Theta.wifiPassword(this@MainActivity, it)) }
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
            addView(pwInput)
        }
        val message = if (afterConnect) {
            "Soll sich die App künftig selbst mit der Kamera verbinden? Android hält die Verbindung dann, " +
                "auch wenn ein anderes WLAN in Reichweite ist. Android fragt dafür einmal nach.\n\n" +
                "Netzwerkname der Kamera und – nur wenn du es geändert hast – das Passwort:"
        } else {
            "Netzwerkname der Kamera (steht unten auf der Kamera bzw. in den WLAN-Einstellungen). " +
                "Das Passwort leer lassen, solange es das Werkspasswort ist (die Ziffern im Namen)."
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
                val pw = pwInput.text.toString().ifEmpty { null }
                if (pw != null && !Theta.isValidPassword(pw)) {
                    pwInput.error = "8–63 Zeichen, keine Umlaute"
                    return@setOnClickListener
                }
                dialog.dismiss()
                val changed = ssid != Theta.savedSsid(this) ||
                    (pw ?: Theta.passwordFor(ssid)) != Theta.wifiPassword(this, ssid)
                Theta.saveSsid(this, ssid)
                Theta.saveWifiPassword(this, ssid, pw)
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
        val review = android.widget.CheckBox(this).apply {
            text = "Nach jeder Aufnahme Kontrollbild zeigen"
            isChecked = Theta.reviewAfterShot(this@MainActivity)
            setPadding(paddingLeft, pad / 2, paddingRight, pad / 2)
        }
        val reviewBox = android.widget.FrameLayout(this).apply {
            setPadding(pad - 8, 0, pad, 0)
            addView(review)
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
            addView(reviewBox)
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
                Theta.setReviewAfterShot(this, review.isChecked)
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
            .setNeutralButton("WLAN-Passwort …") { _, _ -> showPasswordDialog() }
            .show()
    }

    /** Changes the password of the camera's Wi-Fi and stores it for the automatic connection. */
    private fun showPasswordDialog() {
        val ssid = Theta.savedSsid(this) ?: Theta.guessSsid(client.model, client.serial)
        val factory = ssid?.let { Theta.passwordFor(it) }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSingleLine()
            hint = "Neues Passwort (8–63 Zeichen)"
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Kamera-WLAN-Passwort")
            .setMessage(
                "Das neue Passwort gilt, sobald du das WLAN der Kamera mit der WLAN-Taste aus- und wieder einschaltest.\n\n" +
                    "Vergessen? WLAN-Taste und Modus-Taste zusammen über 7 Sekunden halten – dann gilt wieder das " +
                    "Werkspasswort" + (factory?.let { " ($it)" } ?: "") + "."
            )
            .setView(box)
            .setPositiveButton("Ändern", null)
            .setNegativeButton("Abbrechen", null)
            .apply { if (factory != null) setNeutralButton("Werkspasswort", null) }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { input.setText(factory) }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pw = input.text.toString()
                if (!Theta.isValidPassword(pw)) {
                    input.error = "8–63 Zeichen, nur Buchstaben ohne Umlaute, Ziffern und Satzzeichen"
                    return@setOnClickListener
                }
                dialog.dismiss()
                changeWifiPassword(pw)
            }
        }
        dialog.show()
    }

    private fun changeWifiPassword(pw: String) {
        runCamera(
            "Ändere WLAN-Passwort …",
            work = { client.setWifiPassword(pw) },
            done = {
                val saved = Theta.savedSsid(this)
                if (saved != null) {
                    Theta.saveWifiPassword(this, saved, pw)
                    Theta.passwordChangePending = true
                }
                setStatus("Neues WLAN-Passwort gesetzt. Gilt nach WLAN aus/an an der Kamera.")
                AlertDialog.Builder(this)
                    .setTitle("Passwort geändert")
                    .setMessage(
                        "Jetzt an der Kamera die WLAN-Taste drücken (WLAN aus) und noch einmal drücken (WLAN an).\n\n" +
                            if (saved != null) {
                                "Die App verbindet sich danach selbst mit dem neuen Passwort. Android fragt dabei eventuell noch einmal nach."
                            } else {
                                "Danach in den Android-WLAN-Einstellungen das Kamera-WLAN „vergessen“ und mit dem neuen Passwort neu verbinden. " +
                                    "Bequemer: unter „WLAN“ den Netzwerknamen und das Passwort eintragen, dann verbindet sich die App selbst."
                            }
                    )
                    .setPositiveButton("OK", null)
                    .show()
            },
        )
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
        updateExposureBar()
    }

    // ------------------------------------------------------------- Exposure

    private fun shutterLabel(s: Double): String = when {
        s <= 0 -> "Auto"
        s >= 0.3 -> formatNumber(s) + " s"
        else -> "1/" + Math.round(1 / s)
    }

    private fun formatNumber(v: Double): String =
        if (v == Math.floor(v)) v.toLong().toString() else String.format(java.util.Locale.GERMANY, "%.1f", v)

    private fun evLabel(ev: Double): String = when {
        Math.abs(ev) < 0.05 -> "±0 EV"
        else -> (if (ev > 0) "+" else "−") + formatNumber(Math.abs(ev)) + " EV"
    }

    private val wbNames = linkedMapOf(
        "auto" to "Automatisch",
        "daylight" to "Tageslicht",
        "shade" to "Schatten",
        "cloudy-daylight" to "Bewölkt",
        "incandescent" to "Glühlampe 1",
        "_warmWhiteFluorescent" to "Glühlampe 2",
        "_dayLightFluorescent" to "Leuchtstoff Tageslicht",
        "_dayWhiteFluorescent" to "Leuchtstoff Neutralweiß",
        "fluorescent" to "Leuchtstoff Weiß",
        "_bulbFluorescent" to "Leuchtstoff Warmweiß",
    )

    private val wbShort = mapOf(
        "auto" to "WB Auto",
        "daylight" to "Sonne",
        "shade" to "Schatten",
        "cloudy-daylight" to "Wolken",
        "incandescent" to "Glühl. 1",
        "_warmWhiteFluorescent" to "Glühl. 2",
        "_dayLightFluorescent" to "Leuchtst. T",
        "_dayWhiteFluorescent" to "Leuchtst. N",
        "fluorescent" to "Leuchtst. W",
        "_bulbFluorescent" to "Leuchtst. WW",
    )

    private val filterNames = mapOf(
        "off" to "Aus",
        "DR Comp" to "DR-Korrektur (Kontrast)",
        "Noise Reduction" to "Rauschreduzierung",
        "hdr" to "HDR (Stativ)",
        "Hh hdr" to "HDR aus der Hand",
    )

    private val filterShort = mapOf(
        "off" to "Filter aus",
        "DR Comp" to "DR-Korr.",
        "Noise Reduction" to "Rauschred.",
        "hdr" to "HDR",
        "Hh hdr" to "HDR Hand",
    )

    private val programNames = mapOf(
        2 to "Automatik",
        4 to "Zeitvorwahl",
        9 to "ISO-Vorwahl",
        1 to "Manuell",
    )

    private fun programLabel(e: ThetaClient.Exposure): String = when (e.program) {
        1 -> "M ${shutterLabel(e.shutter)}"
        4 -> "Zeit ${shutterLabel(e.shutter)}"
        9 -> "ISO ${e.iso}"
        else -> "Auto"
    }

    private fun updateExposureBar() {
        val e = exposure
        exposureBar.visibility = if (client.connected && !videoMode && e != null) View.VISIBLE else View.GONE
        if (e == null) return
        val ok = client.connected && !busy && !recording
        btnEv.text = if (e.program == 1) "EV –" else evLabel(e.compensation)
        btnWb.text = wbShort[e.whiteBalance] ?: e.whiteBalance
        btnFilter.text = filterShort[e.filter] ?: e.filter
        btnProgram.text = programLabel(e)
        btnEv.isEnabled = ok && e.program != 1 // manual: the camera fixes EV at 0
        btnWb.isEnabled = ok
        btnFilter.isEnabled = ok
        btnProgram.isEnabled = ok
    }

    /** Runs a camera change and reads the exposure back, because the camera may adjust other values. */
    private fun changeExposure(label: String, work: () -> Unit) {
        runCamera(
            label,
            work = {
                work()
                client.getExposure()
            },
            done = { e ->
                exposure = e
                setStatus(exposureSummary(e))
                updateExposureBar()
            },
        )
    }

    private fun exposureSummary(e: ThetaClient.Exposure): String {
        val parts = mutableListOf(programNames[e.program] ?: "Programm ${e.program}")
        if (e.program == 1 || e.program == 4) parts += shutterLabel(e.shutter)
        if (e.program == 1 || e.program == 9) parts += "ISO ${e.iso}"
        if (e.program != 1) parts += evLabel(e.compensation)
        parts += "WB " + (wbNames[e.whiteBalance] ?: e.whiteBalance)
        if (e.filter != "off") parts += "Filter " + (filterNames[e.filter] ?: e.filter)
        return parts.joinToString(" · ")
    }

    private fun <T> pick(title: String, values: List<T>, current: T, label: (T) -> String, apply: (T) -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(values.map(label).toTypedArray(), values.indexOf(current)) { d, i ->
                d.dismiss()
                if (values[i] != current) apply(values[i])
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun pickCompensation() {
        val e = exposure ?: return
        val values = exposureSupport?.compensation ?: return
        val current = values.minByOrNull { Math.abs(it - e.compensation) } ?: 0.0
        pick("Belichtungskorrektur", values, current, ::evLabel) { v ->
            changeExposure("Setze Korrektur …") { client.setOption("exposureCompensation", v) }
        }
    }

    private fun pickWhiteBalance() {
        val e = exposure ?: return
        val values = exposureSupport?.whiteBalance ?: return
        pick("Weißabgleich", values, e.whiteBalance, { wbNames[it] ?: it }) { v ->
            changeExposure("Setze Weißabgleich …") { client.setOption("whiteBalance", v) }
        }
    }

    private fun pickFilter() {
        val e = exposure ?: return
        val values = exposureSupport?.filter ?: return
        pick("Filter", values, e.filter, { filterNames[it] ?: it }) { v ->
            if (v != "off" && e.program != 2) {
                Toast.makeText(this, "Mit Filter belichtet die Kamera automatisch", Toast.LENGTH_LONG).show()
            }
            changeExposure("Setze Filter …") { client.setOption("_filter", v) }
        }
    }

    /** Exposure program with shutter speed and ISO; manual allows long exposures up to 60 s. */
    private fun showProgramDialog() {
        val e = exposure ?: return
        val sup = exposureSupport ?: return
        val pad = (20 * resources.displayMetrics.density).toInt()

        val programs = sup.programs.sortedBy { listOf(2, 4, 9, 1).indexOf(it) }
        val rg = RadioGroup(this)
        val programIds = programs.associateWith { p ->
            RadioButton(this).apply {
                id = View.generateViewId()
                text = programNames[p] ?: "Programm $p"
            }.also { rg.addView(it) }.id
        }
        rg.check(programIds[e.program] ?: programIds.values.first())

        fun spinner(items: List<String>, selected: Int) = android.widget.Spinner(this).apply {
            adapter = android.widget.ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
            setSelection(selected.coerceIn(0, items.size - 1))
        }

        // Shutter priority only goes up to 1/8 s; manual uses the full list.
        val allShutter = sup.shutter.sorted()
        val prioShutter = allShutter.filter { it <= 0.125 + 1e-6 }
        fun nearest(list: List<Double>, v: Double, fallback: Double) =
            list.indices.minByOrNull { Math.abs(list[it] - (if (v > 0) v else fallback)) } ?: 0

        val shutterSpin = spinner(allShutter.map(::shutterLabel), nearest(allShutter, e.shutter, 1.0 / 125))
        val isoSpin = spinner(sup.iso.map { "ISO $it" }, sup.iso.indexOf(if (e.iso > 0) e.iso else 100).coerceAtLeast(0))

        val shutterRow = TextView(this).apply { text = "Verschlusszeit" }
        val isoRow = TextView(this).apply { text = "ISO" }
        val hint = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFAAAAAA.toInt())
        }

        fun refresh() {
            val p = programs.firstOrNull { programIds[it] == rg.checkedRadioButtonId } ?: 2
            val shutterOn = p == 1 || p == 4
            val isoOn = p == 1 || p == 9
            // Keep the chosen speed when switching lists, clamped to what the program allows.
            val list = if (p == 4) prioShutter else allShutter
            val currentLabel = shutterSpin.selectedItem as? String
            val currentValue = allShutter.firstOrNull { shutterLabel(it) == currentLabel } ?: (1.0 / 125)
            shutterSpin.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, list.map(::shutterLabel))
            shutterSpin.setSelection(nearest(list, currentValue, 1.0 / 125))
            shutterSpin.isEnabled = shutterOn
            isoSpin.isEnabled = isoOn
            shutterRow.alpha = if (shutterOn) 1f else 0.4f
            isoRow.alpha = if (isoOn) 1f else 0.4f
            hint.text = when (p) {
                1 -> "Langzeit ab etwa 1 s nur mit Stativ. Die Kamera rechnet danach etwa genauso lange (Rauschunterdrückung). " +
                    "Belichtungskorrektur ist im manuellen Modus aus."
                4 -> "Die Kamera wählt die ISO passend zur Zeit. Längste Zeit: 1/8 s."
                9 -> "Die Kamera wählt die Verschlusszeit passend zur ISO."
                else -> "Die Kamera wählt Zeit und ISO selbst."
            }
        }
        rg.setOnCheckedChangeListener { _, _ -> refresh() }
        refresh()

        val content = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(rg)
            addView(shutterRow.apply { setPadding(0, pad / 2, 0, 0) })
            addView(shutterSpin)
            addView(isoRow.apply { setPadding(0, pad / 2, 0, 0) })
            addView(isoSpin)
            addView(hint.apply { setPadding(0, pad / 2, 0, 0) })
        }
        AlertDialog.Builder(this)
            .setTitle("Belichtungsprogramm")
            .setView(android.widget.ScrollView(this).apply { addView(content) })
            .setPositiveButton("Übernehmen") { _, _ ->
                val p = programs.firstOrNull { programIds[it] == rg.checkedRadioButtonId } ?: 2
                val list = if (p == 4) prioShutter else allShutter
                val shutterValue = list.getOrNull(shutterSpin.selectedItemPosition) ?: (1.0 / 125)
                val isoValue = sup.iso.getOrNull(isoSpin.selectedItemPosition) ?: 100
                changeExposure("Setze Belichtung …") { client.setProgram(p, isoValue, shutterValue) }
            }
            .setNegativeButton("Abbrechen", null)
            .show()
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
            val power = runCatching { client.powerState() }
                .onFailure { android.util.Log.w("ThetaRemote", "power check failed: $it") }
                .getOrNull()
            if (power != null) android.util.Log.i("ThetaRemote", "power check: $power")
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
        val exposure: ThetaClient.Exposure?,
        val support: ThetaClient.ExposureSupport?,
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
                // Diagnosis: what the camera kept from the last session, before the policy touches it.
                runCatching { client.getPowerSettings() }
                    .onSuccess { android.util.Log.i("ThetaRemote", "camera settings at connect: $it") }
                val change = runCatching { Theta.applyPowerPolicy(applicationContext, power) }.getOrNull()
                val video = client.isVideoMode()
                val exp = runCatching { client.getExposure() }
                    .onFailure { android.util.Log.w("ThetaRemote", "exposure read failed", it) }
                    .getOrNull()
                val sup = runCatching { client.getExposureSupport() }.getOrNull()
                android.util.Log.i("ThetaRemote", "exposure: $exp, support: $sup")
                CamState(video, client.isRecording(), power, change, exp, sup)
            },
            done = { st ->
                exposure = st.exposure
                exposureSupport = st.support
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
            work = {
                client.setVideoMode(video)
                if (video) null else runCatching { client.getExposure() }.getOrNull()
            },
            done = { exp ->
                if (exp != null) exposure = exp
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
                val e = exposure
                // Long exposures: the camera exposes, then needs about as long again for noise reduction.
                val longSec = if (e?.program == 1 && e.shutter >= 1) e.shutter else 0.0
                val slow = longSec > 0 || e?.filter?.contains("hdr", ignoreCase = true) == true
                runCamera(
                    when {
                        longSec > 0 -> "Langzeitbelichtung ${shutterLabel(longSec)} … Kamera nicht bewegen"
                        slow -> "HDR-Aufnahme … Kamera nicht bewegen"
                        else -> "Foto wird aufgenommen …"
                    },
                    work = { client.takePicture(timeoutMs = 90_000 + (longSec * 3_000).toLong()) },
                    done = { file ->
                        val name = file.substringAfterLast('/')
                        setStatus("Foto gespeichert: $name")
                        if (Theta.reviewAfterShot(this) && file.isNotEmpty()) {
                            // The viewer loads the full photo; the preview restarts when we come back.
                            startActivity(ViewerActivity.intent(this, ThetaFile(name, file, 0, "")))
                        } else {
                            Toast.makeText(this, "Foto aufgenommen", Toast.LENGTH_SHORT).show()
                            startPreview()
                        }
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
