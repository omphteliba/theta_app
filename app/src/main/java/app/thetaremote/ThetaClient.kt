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

    /** Takes a picture and returns the stored file name/URL once the camera is done. */
    fun takePicture(): String {
        val done = waitForDone(command("camera.takePicture"))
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
