package app.thetaremote

import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import java.io.InputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Process-wide state shared by the activities. */
object Theta {
    val client = ThetaClient()

    /** Camera commands run one after another on this thread. */
    val commands: ExecutorService = Executors.newSingleThreadExecutor()

    /** Receives Wi-Fi events; the current activity sets itself here (callbacks arrive off the main thread). */
    interface WifiListener {
        fun onWifiAvailable()
        fun onWifiLost()
        fun onWifiUnavailable()
    }

    @Volatile var wifiListener: WifiListener? = null
    @Volatile var wifiNetwork: Network? = null
        private set
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null

    // ---- Saved camera network

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("camera", Context.MODE_PRIVATE)

    fun savedSsid(context: Context): String? = prefs(context).getString("ssid", null)?.ifEmpty { null }

    /** True once the user saved a network or declined the offer (stored as ""). */
    fun wifiSetupAnswered(context: Context): Boolean = prefs(context).contains("ssid")

    fun saveSsid(context: Context, ssid: String?) {
        prefs(context).edit().apply { if (ssid == null) remove("ssid") else putString("ssid", ssid) }.apply()
    }

    /** THETA networks are named e.g. "THETAXS00123456.OSC"; the password is the digit part. */
    fun passwordFor(ssid: String): String = ssid.removeSuffix(".OSC").takeLastWhile { it.isDigit() }

    fun isValidSsid(ssid: String): Boolean = passwordFor(ssid).length >= 8

    /** Password the app uses for [ssid]: one the user set, otherwise the factory default (digits). */
    fun wifiPassword(context: Context, ssid: String): String =
        prefs(context).getString("pw:$ssid", null) ?: passwordFor(ssid)

    /** True if a password other than the factory default is stored for [ssid]. */
    fun hasCustomPassword(context: Context, ssid: String): Boolean = prefs(context).contains("pw:$ssid")

    /** Stores the password for [ssid]; null or the factory default removes the entry. */
    fun saveWifiPassword(context: Context, ssid: String, password: String?) {
        prefs(context).edit().apply {
            if (password == null || password == passwordFor(ssid)) remove("pw:$ssid") else putString("pw:$ssid", password)
        }.apply()
    }

    /** The camera accepts 8–63 printable ASCII characters (WPA2 passphrase). */
    fun isValidPassword(password: String): Boolean =
        password.length in 8..63 && password.all { it in ' '..'~' }

    /**
     * Set after the camera accepted a new password: the camera switches to it
     * only when its Wi-Fi goes off, so the network request is rebuilt with the
     * new password the next time the connection drops.
     */
    @Volatile var passwordChangePending = false

    /** Best guess of the network name from the serial number (THETA S: "THETAXS" + serial + ".OSC"). */
    fun guessSsid(model: String, serial: String): String? {
        val digits = serial.filter { it.isDigit() }
        if (digits.length < 8) return null
        return if (model.trim().endsWith("THETA S")) "THETAXS$digits.OSC" else "THETA$digits.OSC"
    }

    // ---- Review after a shot

    /** Show each new photo in full resolution right after it was taken. */
    fun reviewAfterShot(context: Context): Boolean = prefs(context).getBoolean("review", true)

    fun setReviewAfterShot(context: Context, on: Boolean) = prefs(context).edit().putBoolean("review", on).apply()

    // ---- Automatic power settings

    /** Factory defaults of the THETA S: sleep after 5 min, power off after 10 min. */
    private val DEFAULT_BATTERY = ThetaClient.PowerSettings(300, 600)

    fun autoPower(context: Context): Boolean = prefs(context).getBoolean("autoPower", true)

    fun setAutoPower(context: Context, on: Boolean) = prefs(context).edit().putBoolean("autoPower", on).apply()

    /** The user's own delays (from the settings dialog); used whenever the camera is not on external power. */
    fun batterySettings(context: Context): ThetaClient.PowerSettings {
        val p = prefs(context)
        return ThetaClient.PowerSettings(
            p.getInt("batSleep", DEFAULT_BATTERY.sleepDelay),
            p.getInt("batOff", DEFAULT_BATTERY.offDelay),
        )
    }

    fun saveBatterySettings(context: Context, s: ThetaClient.PowerSettings) =
        prefs(context).edit().putInt("batSleep", s.sleepDelay).putInt("batOff", s.offDelay).apply()

    /**
     * Brings the camera's delays in line with the user's wishes:
     * - automatic mode and external power: never sleep, never turn off
     * - otherwise: the user's own settings
     * Without automatic mode the camera is only touched when [force] is set
     * (i.e. the user just saved the dialog). Returns the applied settings, or
     * null if nothing had to change. Call off the main thread.
     */
    fun applyPowerPolicy(
        context: Context,
        power: ThetaClient.PowerState?,
        force: Boolean = false,
    ): ThetaClient.PowerSettings? {
        val auto = autoPower(context)
        if (!auto && !force) return null
        val target = when {
            auto && power?.external == true -> ThetaClient.PowerSettings(ThetaClient.NEVER, ThetaClient.NEVER)
            auto && power?.external == null && !force -> return null // unknown power state: leave it alone
            else -> batterySettings(context)
        }
        if (client.getPowerSettings() == target) return null
        client.setPowerSettings(target)
        return target
    }

    // ---- Network request

    /**
     * With a saved SSID the app asks Android for exactly that network
     * (WifiNetworkSpecifier). Android then connects to it itself and keeps the
     * connection while the app holds the request, even if a known Wi-Fi with
     * internet is in range. Without a saved SSID we take whatever Wi-Fi the
     * user connected to. In both cases the process is bound to that network,
     * because the camera AP has no internet and Android would otherwise route
     * requests over mobile data.
     */
    fun startWifi(context: Context) {
        if (wifiCallback != null) return
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        val builder = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val ssid = savedSsid(context)
        if (ssid != null && isValidSsid(ssid)) {
            builder.setNetworkSpecifier(
                WifiNetworkSpecifier.Builder()
                    .setSsid(ssid)
                    .setWpa2Passphrase(wifiPassword(context, ssid))
                    .build(),
            )
        }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                cm.bindProcessToNetwork(network)
                wifiNetwork = network
                wifiListener?.onWifiAvailable()
            }

            override fun onLost(network: Network) {
                if (wifiNetwork == network) {
                    cm.bindProcessToNetwork(null)
                    wifiNetwork = null
                }
                wifiListener?.onWifiLost()
            }

            override fun onUnavailable() {
                // Camera not found or the user declined the system dialog; the request is dead now.
                wifiCallback = null
                wifiListener?.onWifiUnavailable()
            }
        }
        cm.requestNetwork(builder.build(), cb)
        wifiCallback = cb
    }

    fun stopWifi(context: Context) {
        val cb = wifiCallback
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        if (cb != null) {
            try { cm.unregisterNetworkCallback(cb) } catch (_: Exception) {}
        }
        cm.bindProcessToNetwork(null)
        wifiCallback = null
        wifiNetwork = null
    }

    fun restartWifi(context: Context) {
        stopWifi(context)
        startWifi(context)
    }

    // ---- Download bookkeeping

    private fun dlPrefs(context: Context) =
        context.applicationContext.getSharedPreferences("downloaded", Context.MODE_PRIVATE)

    private fun dlKey(f: ThetaFile) = "${f.name}|${f.size}|${f.date}"

    fun isSaved(context: Context, f: ThetaFile) = dlPrefs(context).getBoolean(dlKey(f), false)

    private fun markSaved(context: Context, f: ThetaFile) = dlPrefs(context).edit().putBoolean(dlKey(f), true).apply()

    /** Downloads [f] from the camera into Pictures/Theta or Movies/Theta. Call off the main thread. */
    fun saveToGallery(context: Context, f: ThetaFile, onProgress: (done: Long, total: Long) -> Unit) {
        client.openFull(f).use { s ->
            saveStream(context, f, s.input, if (s.length > 0) s.length else f.size, onProgress)
        }
    }

    /** Writes already loaded data (e.g. from the photo viewer) to the gallery. */
    fun saveStream(
        context: Context,
        f: ThetaFile,
        input: InputStream,
        total: Long,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
    ) {
        val resolver = context.contentResolver
        val collection = if (f.isVideo) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
            put(MediaStore.MediaColumns.MIME_TYPE, if (f.isVideo) "video/mp4" else "image/jpeg")
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                (if (f.isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) + "/Theta",
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: throw ThetaException("Datei konnte nicht angelegt werden")
        try {
            val out = resolver.openOutputStream(uri) ?: throw ThetaException("Datei konnte nicht geöffnet werden")
            out.use {
                val buf = ByteArray(64 * 1024)
                var done = 0L
                var lastReport = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    it.write(buf, 0, n)
                    done += n
                    if (done - lastReport > 256 * 1024) {
                        onProgress(done, total)
                        lastReport = done
                    }
                }
                onProgress(done, total)
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            markSaved(context, f)
        } catch (e: Exception) {
            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
            throw e
        }
    }
}

/** targetSdk 35+ draws edge-to-edge; keep content clear of the system bars and the camera cutout. */
@Suppress("DEPRECATION")
fun View.padForSystemBars() {
    setOnApplyWindowInsetsListener { v, insets ->
        val cut = insets.displayCutout
        v.setPadding(
            maxOf(insets.systemWindowInsetLeft, cut?.safeInsetLeft ?: 0),
            maxOf(insets.systemWindowInsetTop, cut?.safeInsetTop ?: 0),
            maxOf(insets.systemWindowInsetRight, cut?.safeInsetRight ?: 0),
            maxOf(insets.systemWindowInsetBottom, cut?.safeInsetBottom ?: 0),
        )
        insets
    }
    requestApplyInsets()
}

fun formatSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / (1024.0 * 1024))
    else -> String.format("%d KB", bytes / 1024)
}
