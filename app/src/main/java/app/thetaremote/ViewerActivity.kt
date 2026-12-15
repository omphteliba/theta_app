package app.thetaremote

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import java.io.ByteArrayInputStream

/** Shows one photo from the camera in the 360° view and lets the user save it. */
class ViewerActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())

    private lateinit var file: ThetaFile
    private lateinit var pano: PanoramaView
    private lateinit var status: TextView
    private lateinit var btnSave: Button
    private lateinit var loading: ProgressBar

    /** Original JPEG as loaded from the camera; saved 1:1 so nothing is transferred twice. */
    private var jpeg: ByteArray? = null
    @Volatile private var destroyed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_viewer)
        findViewById<View>(R.id.root).padForSystemBars()

        file = ThetaFile(
            name = intent.getStringExtra(EXTRA_NAME) ?: "",
            ref = intent.getStringExtra(EXTRA_REF) ?: "",
            size = intent.getLongExtra(EXTRA_SIZE, 0),
            date = intent.getStringExtra(EXTRA_DATE) ?: "",
        )
        pano = findViewById(R.id.pano)
        status = findViewById(R.id.status)
        btnSave = findViewById(R.id.btnSave)
        loading = findViewById(R.id.loading)
        val hint = findViewById<TextView>(R.id.viewHint)
        pano.onModeChanged = { flat ->
            hint.text = if (flat) "Flach · zoomen/verschieben · Doppeltipp: 360°" else "360° · wischen/zoomen · Doppeltipp: flach"
        }

        btnSave.setOnClickListener { save() }
        updateTitle()
        load()
    }

    override fun onResume() {
        super.onResume()
        pano.onResume()
    }

    override fun onPause() {
        pano.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        destroyed = true
        super.onDestroy()
    }

    private fun updateTitle() {
        val saved = if (Theta.isSaved(this, file)) "  ✓ auf dem Handy" else ""
        val size = if (file.size > 0) formatSize(file.size) else "lädt …"
        status.text = "${file.name}  ·  $size$saved"
    }

    private fun load() {
        Theta.commands.execute {
            val result = runCatching {
                val bytes = Theta.client.openFull(file).use { it.input.readBytes() }
                // Full THETA S photos are 5376 x 2688; halve until it fits a GL texture comfortably.
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / sample > MAX_TEXTURE_WIDTH) sample *= 2
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                    ?: throw ThetaException("Bild konnte nicht gelesen werden")
                bytes to bmp
            }
            main.post {
                if (destroyed) return@post
                loading.visibility = View.GONE
                result.onSuccess { (bytes, bmp): Pair<ByteArray, Bitmap> ->
                    jpeg = bytes
                    // Opened right after a shot the size is not known in advance.
                    if (file.size <= 0) {
                        file = file.copy(size = bytes.size.toLong())
                        updateTitle()
                    }
                    pano.setBitmap(bmp)
                    btnSave.isEnabled = true
                    if (Theta.isSaved(this, file)) btnSave.text = "Nochmal aufs Handy laden"
                }.onFailure {
                    status.text = "Fehler beim Laden: ${it.message}"
                }
            }
        }
    }

    private fun save() {
        val bytes = jpeg ?: return
        btnSave.isEnabled = false
        Theta.commands.execute {
            val r = runCatching { Theta.saveStream(applicationContext, file, ByteArrayInputStream(bytes), bytes.size.toLong()) }
            main.post {
                if (destroyed) return@post
                r.onSuccess {
                    updateTitle()
                    btnSave.text = "Gespeichert in Bilder/Theta"
                }.onFailure {
                    status.text = "Fehler beim Speichern: ${it.message}"
                    btnSave.isEnabled = true
                }
            }
        }
    }

    companion object {
        private const val EXTRA_NAME = "name"
        private const val EXTRA_REF = "ref"
        private const val EXTRA_SIZE = "size"
        private const val EXTRA_DATE = "date"
        private const val MAX_TEXTURE_WIDTH = 4096

        fun intent(context: Context, f: ThetaFile): Intent =
            Intent(context, ViewerActivity::class.java)
                .putExtra(EXTRA_NAME, f.name)
                .putExtra(EXTRA_REF, f.ref)
                .putExtra(EXTRA_SIZE, f.size)
                .putExtra(EXTRA_DATE, f.date)
    }
}
