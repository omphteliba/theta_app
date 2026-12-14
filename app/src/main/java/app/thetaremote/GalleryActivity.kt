package app.thetaremote

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import java.util.concurrent.Executors

class GalleryActivity : Activity() {

    private val client get() = Theta.client
    private val main = Handler(Looper.getMainLooper())
    private val thumbExec = Executors.newSingleThreadExecutor()
    private val thumbs = LruCache<String, Bitmap>(200)
    private val pendingThumbs = HashSet<String>()

    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var btnReload: Button
    private lateinit var btnAll: Button
    private lateinit var adapter: FileAdapter

    private var files: List<ThetaFile> = emptyList()
    private var busy = false
    @Volatile private var destroyed = false

    private fun isSaved(f: ThetaFile) = Theta.isSaved(this, f)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_gallery)
        findViewById<View>(R.id.root).padForSystemBars()

        status = findViewById(R.id.status)
        progress = findViewById(R.id.progress)
        btnReload = findViewById(R.id.btnReload)
        btnAll = findViewById(R.id.btnAll)
        val list = findViewById<ListView>(R.id.list)

        adapter = FileAdapter()
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ ->
            val f = files[pos]
            if (!f.isVideo) {
                startActivity(ViewerActivity.intent(this, f))
            } else if (isSaved(f)) {
                AlertDialog.Builder(this)
                    .setMessage("${f.name} wurde schon geladen. Nochmal herunterladen?")
                    .setPositiveButton("Ja") { _, _ -> download(listOf(f)) }
                    .setNegativeButton("Nein", null)
                    .show()
            } else {
                download(listOf(f))
            }
        }
        btnReload.setOnClickListener { reload() }
        btnAll.setOnClickListener {
            val todo = files.filterNot(::isSaved)
            if (todo.isEmpty()) {
                status.text = "Alles schon geladen"
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setMessage("${todo.size} neue Dateien (${formatSize(todo.sumOf { it.size })}) herunterladen?")
                .setPositiveButton("Laden") { _, _ -> download(todo) }
                .setNegativeButton("Abbrechen", null)
                .show()
        }
        reload()
    }

    override fun onResume() {
        super.onResume()
        adapter.notifyDataSetChanged() // the viewer may have saved files
    }

    override fun onDestroy() {
        destroyed = true
        thumbExec.shutdownNow()
        super.onDestroy()
    }

    private fun setBusy(b: Boolean) {
        busy = b
        btnReload.isEnabled = !b
        btnAll.isEnabled = !b
    }

    private fun reload() {
        if (busy) return
        setBusy(true)
        status.text = "Lade Liste …"
        Theta.commands.execute {
            val r = runCatching { client.listFiles() }
            main.post {
                if (destroyed) return@post
                setBusy(false)
                r.onSuccess {
                    files = it
                    adapter.notifyDataSetChanged()
                    status.text = "${it.size} Dateien auf der Kamera"
                }.onFailure { status.text = "Fehler: ${it.message}" }
            }
        }
    }

    private fun download(list: List<ThetaFile>) {
        if (busy || list.isEmpty()) return
        setBusy(true)
        progress.visibility = View.VISIBLE
        progress.progress = 0
        Theta.commands.execute {
            var ok = 0
            var error: String? = null
            for ((i, f) in list.withIndex()) {
                if (destroyed) break
                main.post { status.text = "Lade ${i + 1}/${list.size}: ${f.name}" }
                try {
                    Theta.saveToGallery(applicationContext, f) { done, total ->
                        val p = if (total > 0) (done * 1000 / total).toInt() else 0
                        main.post { progress.progress = p }
                    }
                    ok++
                    main.post { adapter.notifyDataSetChanged() }
                } catch (e: Exception) {
                    error = "${f.name}: ${e.message}"
                    break
                }
            }
            main.post {
                if (destroyed) return@post
                setBusy(false)
                progress.visibility = View.GONE
                status.text = buildString {
                    append("$ok Datei(en) gespeichert in Bilder/Theta bzw. Filme/Theta")
                    if (error != null) append("\nFehler bei $error")
                }
            }
        }
    }

    private fun loadThumb(f: ThetaFile) {
        if (!pendingThumbs.add(f.ref)) return
        thumbExec.execute {
            val bmp = try {
                client.openThumbnail(f).use { s ->
                    val bytes = s.input.readBytes()
                    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                }
            } catch (_: Exception) {
                null
            }
            main.post {
                if (destroyed) return@post
                if (bmp != null) {
                    // Allow reloading if the cache later evicts it; failed thumbs are not retried.
                    pendingThumbs.remove(f.ref)
                    thumbs.put(f.ref, bmp)
                    adapter.notifyDataSetChanged()
                }
            }
        }
    }

    private inner class FileAdapter : BaseAdapter() {
        override fun getCount() = files.size
        override fun getItem(position: Int) = files[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_file, parent, false)
            val f = files[position]
            v.findViewById<TextView>(R.id.name).text = (if (f.isVideo) "🎬 " else "📷 ") + f.name
            v.findViewById<TextView>(R.id.details).text = "${f.date}  ·  ${formatSize(f.size)}"
            v.findViewById<TextView>(R.id.saved).text = if (isSaved(f)) "✓" else ""
            val img = v.findViewById<ImageView>(R.id.thumb)
            val bmp = thumbs.get(f.ref)
            img.setImageBitmap(bmp)
            if (bmp == null) loadThumb(f)
            return v
        }
    }
}
