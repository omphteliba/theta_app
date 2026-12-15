package app.thetaremote

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

class ThetaException(message: String, val code: String? = null) : Exception(message)

data class ThetaFile(
    val name: String,
    /** v2.1: full HTTP URL ("fileUrl"), v2.0: camera-internal path ("uri"). */
    val ref: String,
    val size: Long,
    val date: String,
) {
    val isVideo: Boolean get() = name.lowercase().endsWith(".mp4") || name.lowercase().endsWith(".mov")
}

/** A raw binary response from the camera; close() releases the connection. */
class ThetaStream(private val conn: HttpURLConnection, val length: Long) : AutoCloseable {
    val input: InputStream = BufferedInputStream(conn.inputStream, 64 * 1024)
    override fun close() {
        try { input.close() } catch (_: Exception) {}
        conn.disconnect()
    }
}

/**
 * Client for the Open Spherical Camera API as implemented by RICOH THETA S / SC.
 *
 * Depending on firmware these cameras start in API v2.0 (session based, vendor
 * commands prefixed with "_") and can be switched to v2.1. [connect] switches to
 * v2.1 when the camera supports it and otherwise keeps using v2.0.
 */
class ThetaClient(private val base: String = "http://192.168.1.1") {

    companion object {
        /** THETA S/SC value for "never" in sleepDelay / offDelay. */
        const val NEVER = 65535

        /** THETA S shutter speeds in seconds (manual: all; shutter priority: up to 1/8 s). */
        val S_SHUTTER = listOf(
            0.00015625, 0.0002, 0.00025, 0.0003125, 0.0004, 0.0005, 0.000625, 0.0008, 0.001, 0.00125,
            0.0015625, 0.002, 0.0025, 0.003125, 0.004, 0.005, 0.00625, 0.008, 0.01, 0.0125, 0.01666666,
            0.02, 0.025, 0.03333333, 0.04, 0.05, 0.06666666, 0.07692307, 0.1, 0.125, 0.16666666, 0.2,
            0.25, 0.33333333, 0.4, 0.5, 0.625, 0.76923076, 1.0, 1.3, 1.6, 2.0, 2.5, 3.2, 4.0, 5.0, 6.0,
            8.0, 10.0, 13.0, 15.0, 20.0, 25.0, 30.0, 60.0,
        )
    }

    var model: String = ""
        private set
    var firmware: String = ""
        private set
    var serial: String = ""
        private set
    @Volatile var v21: Boolean = false
        private set
    @Volatile var connected: Boolean = false
        private set

    @Volatile private var sessionId: String? = null

    // ---------------------------------------------------------------- HTTP

    private fun open(path: String, method: String, readTimeoutMs: Int): HttpURLConnection {
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 5000
        c.readTimeout = readTimeoutMs
        c.useCaches = false
        return c
    }

    private fun sendJson(c: HttpURLConnection, body: JSONObject) {
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json;charset=utf-8")
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        c.setFixedLengthStreamingMode(bytes.size)
        c.outputStream.use { it.write(bytes) }
    }

    private fun readJson(c: HttpURLConnection): JSONObject {
        try {
            val code = c.responseCode
            val stream = if (code >= 400) c.errorStream else c.inputStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val json = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw ThetaException("Unerwartete Antwort (HTTP $code)")
            }
            if (json.optString("state") == "error" || json.has("error")) {
                val err = json.optJSONObject("error")
                val errCode = err?.optString("code")
                throw ThetaException(err?.optString("message")?.ifEmpty { null } ?: errCode ?: "Kamerafehler", errCode)
            }
            return json
        } finally {
            c.disconnect()
        }
    }

    private fun getJson(path: String): JSONObject = readJson(open(path, "GET", 10_000))

    private fun postJson(path: String, body: JSONObject, readTimeoutMs: Int = 20_000): JSONObject {
        val c = open(path, "POST", readTimeoutMs)
        sendJson(c, body)
        return readJson(c)
    }

    private fun execute(name: String, params: JSONObject = JSONObject(), readTimeoutMs: Int = 20_000): JSONObject =
        postJson("/osc/commands/execute", JSONObject().put("name", name).put("parameters", params), readTimeoutMs)

    /** Execute a command that returns binary data instead of JSON. */
    private fun executeBinary(name: String, params: JSONObject, readTimeoutMs: Int): ThetaStream {
        val c = open("/osc/commands/execute", "POST", readTimeoutMs)
        sendJson(c, JSONObject().put("name", name).put("parameters", params))
        val code = c.responseCode
        if (code >= 400) {
            readJson(c) // throws with the camera's error message
            throw ThetaException("HTTP $code")
        }
        return ThetaStream(c, c.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L)
    }

    /**
     * Run a command; in v2.0 mode the session id is added and the session is
     * re-created once if the camera reports it as expired.
     */
    private fun command(name: String, params: JSONObject = JSONObject(), readTimeoutMs: Int = 20_000): JSONObject {
        if (v21) return execute(name, params, readTimeoutMs)
        if (sessionId == null) startSession()
        return try {
            execute(name, JSONObject(params.toString()).put("sessionId", sessionId), readTimeoutMs)
        } catch (e: ThetaException) {
            if (e.code != "invalidSessionId") throw e
            startSession()
            execute(name, JSONObject(params.toString()).put("sessionId", sessionId), readTimeoutMs)
        }
    }

    private fun startSession() {
        val r = execute("camera.startSession", JSONObject().put("timeout", 600))
        sessionId = r.getJSONObject("results").getString("sessionId")
    }

    private fun waitForDone(initial: JSONObject, timeoutMs: Long = 60_000): JSONObject {
        var r = initial
        val deadline = System.currentTimeMillis() + timeoutMs
        while (r.optString("state") == "inProgress") {
            if (System.currentTimeMillis() > deadline) throw ThetaException("Zeitüberschreitung beim Warten auf die Kamera")
            Thread.sleep(500)
            r = postJson("/osc/commands/status", JSONObject().put("id", r.getString("id")))
        }
        return r
    }

    // ------------------------------------------------------------- Public

    fun connect() {
        connected = false
        val info = getJson("/osc/info")
        model = info.optString("model")
        firmware = info.optString("firmwareVersion")
        serial = info.optString("serialNumber")
        val levels = info.optJSONArray("apiLevel") ?: JSONArray()
        val supportsV21 = (0 until levels.length()).any { levels.optInt(it) == 2 }

        v21 = false
        sessionId = null
        if (supportsV21) {
            // Camera may already be in v2.1 mode (getOptions without session only works there).
            val already = try {
                execute("camera.getOptions", JSONObject().put("optionNames", JSONArray().put("clientVersion")))
                    .getJSONObject("results").getJSONObject("options").optInt("clientVersion") == 2
            } catch (_: Exception) {
                false
            }
            if (already) {
                v21 = true
            } else {
                startSession()
                execute(
                    "camera.setOptions",
                    JSONObject().put("sessionId", sessionId).put("options", JSONObject().put("clientVersion", 2)),
                )
                v21 = true
                sessionId = null
            }
        } else {
            startSession()
        }
        connected = true
    }

    fun disconnect() {
        if (!v21 && sessionId != null) {
            try { execute("camera.closeSession", JSONObject().put("sessionId", sessionId)) } catch (_: Exception) {}
        }
        sessionId = null
        connected = false
    }

    /** Auto sleep / power-off delays in seconds; [NEVER] means disabled. */
    data class PowerSettings(val sleepDelay: Int, val offDelay: Int)

    fun getPowerSettings(): PowerSettings {
        val o = command("camera.getOptions", JSONObject().put("optionNames", JSONArray().put("sleepDelay").put("offDelay")))
            .getJSONObject("results").getJSONObject("options")
        return PowerSettings(o.optInt("sleepDelay", -1), o.optInt("offDelay", -1))
    }

    /** Sets both delays; done one by one so an error names the option the camera rejected. */
    fun setPowerSettings(p: PowerSettings) {
        for ((name, value) in listOf("sleepDelay" to p.sleepDelay, "offDelay" to p.offDelay)) {
            try {
                command("camera.setOptions", JSONObject().put("options", JSONObject().put(name, value)))
            } catch (e: ThetaException) {
                val label = if (name == "sleepDelay") "Ruhezustand" else "Ausschalten"
                throw ThetaException("$label: ${e.message}", e.code)
            }
        }
    }

    /**
     * Sets the password of the camera's own Wi-Fi (direct mode). The camera
     * accepts 8–63 printable ASCII characters and cannot report the value back.
     * It takes effect only after the camera's Wi-Fi was switched off and on.
     */
    fun setWifiPassword(password: String) {
        command("camera.setOptions", JSONObject().put("options", JSONObject().put("wifiPassword", password)))
    }

    // ------------------------------------------------------------ Exposure

    /**
     * Photo exposure settings. [program]: 1 manual, 2 auto, 4 shutter priority,
     * 9 ISO priority. [iso] and [shutter] are 0 when the camera chooses them.
     */
    data class Exposure(
        val program: Int,
        val compensation: Double,
        val iso: Int,
        val shutter: Double,
        val whiteBalance: String,
        val filter: String,
    )

    /** Values the camera offers; falls back to the THETA S lists from the API reference. */
    data class ExposureSupport(
        val programs: List<Int>,
        val compensation: List<Double>,
        val iso: List<Int>,
        val shutter: List<Double>,
        val whiteBalance: List<String>,
        val filter: List<String>,
    )

    private val exposureNames = listOf("exposureProgram", "exposureCompensation", "iso", "shutterSpeed", "whiteBalance", "_filter")

    private fun getOptions(names: List<String>): JSONObject =
        command("camera.getOptions", JSONObject().put("optionNames", JSONArray(names)))
            .getJSONObject("results").getJSONObject("options")

    fun getExposure(): Exposure {
        val o = getOptions(exposureNames)
        return Exposure(
            program = o.optInt("exposureProgram", 2),
            compensation = o.optDouble("exposureCompensation", 0.0).let { if (it.isNaN()) 0.0 else it },
            iso = o.optInt("iso", 0),
            shutter = o.optDouble("shutterSpeed", 0.0).let { if (it.isNaN()) 0.0 else it },
            whiteBalance = o.optString("whiteBalance", "auto"),
            filter = o.optString("_filter", "off"),
        )
    }

    fun getExposureSupport(): ExposureSupport {
        val o = runCatching { getOptions(exposureNames.map { it + "Support" }) }.getOrDefault(JSONObject())
        fun ints(name: String) = o.optJSONArray(name)?.let { a -> (0 until a.length()).map { a.optInt(it) } }
        fun doubles(name: String) = o.optJSONArray(name)?.let { a -> (0 until a.length()).map { a.optDouble(it) } }
        fun strings(name: String) = o.optJSONArray(name)?.let { a -> (0 until a.length()).map { a.optString(it) } }
        return ExposureSupport(
            programs = ints("exposureProgramSupport")?.filter { it in listOf(1, 2, 4, 9) }?.takeIf { it.isNotEmpty() } ?: listOf(2, 4, 9, 1),
            compensation = doubles("exposureCompensationSupport")
                ?: listOf(-2.0, -1.7, -1.3, -1.0, -0.7, -0.3, 0.0, 0.3, 0.7, 1.0, 1.3, 1.7, 2.0),
            iso = ints("isoSupport")?.filter { it > 0 }?.takeIf { it.size > 1 }
                ?: listOf(100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600),
            shutter = doubles("shutterSpeedSupport")?.filter { it > 0 }?.takeIf { it.size > 1 } ?: S_SHUTTER,
            whiteBalance = strings("whiteBalanceSupport")?.filter { it != "_colorTemperature" }
                ?: listOf("auto", "daylight", "shade", "cloudy-daylight", "incandescent", "_warmWhiteFluorescent",
                    "_dayLightFluorescent", "_dayWhiteFluorescent", "fluorescent", "_bulbFluorescent"),
            filter = strings("_filterSupport") ?: listOf("off", "DR Comp", "Noise Reduction", "hdr"),
        )
    }

    /** Sets one exposure option; the camera may adjust others (e.g. a filter forces the auto program). */
    fun setOption(name: String, value: Any) {
        command("camera.setOptions", JSONObject().put("options", JSONObject().put(name, value)))
    }

    /**
     * Switches the exposure program and sets the values it needs in one go.
     * A filter is turned off first, because a filter forces the auto program.
     */
    fun setProgram(program: Int, iso: Int, shutter: Double) {
        val o = JSONObject().put("exposureProgram", program)
        if (program == 1 || program == 9) o.put("iso", iso)
        if (program == 1 || program == 4) o.put("shutterSpeed", shutter)
        if (program != 2) setOption("_filter", "off")
        command("camera.setOptions", JSONObject().put("options", o))
    }

    /**
     * Battery level (0..1) and whether external power is connected.
     * THETA S/SC report "_batteryState": "charging" / "charged" on USB power, "disconnect" on battery.
     */
    data class PowerState(val level: Double?, val external: Boolean?, val raw: String)

    fun powerState(): PowerState {
        val st = postJson("/osc/state", JSONObject()).getJSONObject("state")
        val raw = st.optString("_batteryState")
        val external = when (raw) {
            "charging", "charged" -> true
            "disconnect" -> false
            else -> null
        }
        return PowerState(st.optDouble("batteryLevel").takeUnless { it.isNaN() }, external, raw)
    }

    fun batteryLevel(): Double? = try {
        postJson("/osc/state", JSONObject()).getJSONObject("state").optDouble("batteryLevel").takeUnless { it.isNaN() }
    } catch (_: Exception) {
        null
    }

    /** True when the camera is currently recording video. */
    fun isRecording(): Boolean = try {
        postJson("/osc/state", JSONObject()).getJSONObject("state").optString("_captureStatus") == "shooting"
    } catch (_: Exception) {
        false
    }

    fun isVideoMode(): Boolean {
        val r = command("camera.getOptions", JSONObject().put("optionNames", JSONArray().put("captureMode")))
        val mode = r.getJSONObject("results").getJSONObject("options").optString("captureMode")
        return mode == "video" || mode == "_video"
    }

    fun setVideoMode(video: Boolean) {
        val mode = when {
            !video -> "image"
            v21 -> "video"
            else -> "_video"
        }
        command("camera.setOptions", JSONObject().put("options", JSONObject().put("captureMode", mode)))
    }

    /**
     * Takes a picture and returns the stored file name/URL once the camera is done.
     * Long exposures and HDR need a longer [timeoutMs].
     */
    fun takePicture(timeoutMs: Long = 60_000): String {
        val done = waitForDone(command("camera.takePicture"), timeoutMs)
        val results = done.optJSONObject("results")
        return results?.optString("fileUrl")?.ifEmpty { null } ?: results?.optString("fileUri") ?: ""
    }

    fun startVideo() {
        command(if (v21) "camera.startCapture" else "camera._startCapture")
    }

    fun stopVideo() {
        val r = command(if (v21) "camera.stopCapture" else "camera._stopCapture", readTimeoutMs = 60_000)
        waitForDone(r)
    }

    /** Opens the MJPEG live preview stream (image mode only). */
    fun openLivePreview(): ThetaStream =
        if (v21) {
            executeBinary("camera.getLivePreview", JSONObject(), 10_000)
        } else {
            if (sessionId == null) startSession()
            executeBinary("camera._getLivePreview", JSONObject().put("sessionId", sessionId), 10_000)
        }

    fun listFiles(): List<ThetaFile> {
        val out = ArrayList<ThetaFile>()
        if (v21) {
            var start = 0
            while (true) {
                val r = execute(
                    "camera.listFiles",
                    JSONObject().put("fileType", "all").put("startPosition", start)
                        .put("entryCount", 100).put("maxThumbSize", 0),
                ).getJSONObject("results")
                val entries = r.getJSONArray("entries")
                for (i in 0 until entries.length()) {
                    val e = entries.getJSONObject(i)
                    out += ThetaFile(e.optString("name"), e.optString("fileUrl"), e.optLong("size"), e.optString("dateTimeZone"))
                }
                start += entries.length()
                if (entries.length() == 0 || start >= r.optInt("totalEntries") || start >= 2000) break
            }
        } else {
            var token: String? = null
            while (true) {
                val p = JSONObject().put("entryCount", 100).put("detail", false)
                if (token != null) p.put("continuationToken", token)
                val r = execute("camera._listAll", p).getJSONObject("results")
                val entries = r.getJSONArray("entries")
                for (i in 0 until entries.length()) {
                    val e = entries.getJSONObject(i)
                    out += ThetaFile(e.optString("name"), e.optString("uri"), e.optLong("size"), e.optString("dateTimeZone"))
                }
                token = r.optString("continuationToken").ifEmpty { null }
                if (token == null || entries.length() == 0 || out.size >= 2000) break
            }
        }
        return out
    }

    fun openThumbnail(f: ThetaFile): ThetaStream = openFile(f, thumb = true)

    fun openFull(f: ThetaFile): ThetaStream = openFile(f, thumb = false)

    private fun openFile(f: ThetaFile, thumb: Boolean): ThetaStream {
        if (v21) {
            val url = if (thumb) f.ref + "?type=thumb" else f.ref
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 5000
            c.readTimeout = 60_000
            val code = c.responseCode
            if (code >= 400) {
                c.disconnect()
                throw ThetaException("Download fehlgeschlagen (HTTP $code)")
            }
            return ThetaStream(c, c.contentLengthLong)
        }
        return if (f.isVideo) {
            executeBinary(
                "camera._getVideo",
                JSONObject().put("fileUri", f.ref).put("_type", if (thumb) "thumb" else "full"),
                60_000,
            )
        } else {
            executeBinary(
                "camera.getImage",
                JSONObject().put("fileUri", f.ref).put("_type", if (thumb) "thumb" else "image"),
                60_000,
            )
        }
    }
}

/** Splits a multipart MJPEG stream into individual JPEG frames. */
class MjpegReader(private val input: InputStream) {
    private val buf = ByteArrayOutputStream(128 * 1024)

    fun nextFrame(): ByteArray? {
        // Seek to Start-Of-Image (FF D8).
        var prev = -1
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (prev == 0xFF && b == 0xD8) break
            prev = b
        }
        buf.reset()
        buf.write(0xFF)
        buf.write(0xD8)
        // Copy until End-Of-Image (FF D9).
        prev = -1
        while (true) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            if (prev == 0xFF && b == 0xD9) return buf.toByteArray()
            prev = b
        }
    }
}
