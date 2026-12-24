package com.textureupscaler.app

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.provider.DocumentsContract
import kotlin.concurrent.thread

/** What both screens show. One copy for the whole app, so the panels can live on different displays. */
@SuppressLint("StaticFieldLeak")                 // holds the application context only
object Hub {
    private lateinit var ctx: Context
    lateinit var presets: Presets
    lateinit var links: Links
    private lateinit var library: Library
    val prefs by lazy { ctx.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<() -> Unit>()
    var host: MainActivity? = null

    // ---- shown on screen
    var games = listOf<Game>()
    var scanning = false
    var unknown = 0
    var selected: Game? = null
    var text = "Ready"
    var detail = ""
    var using = ""
    var done = 0
    var total = 0
    var before: Bitmap? = null
    var after: Bitmap? = null
    var beforeSize = ""
    private var jobTitle: String? = null
    private var jobIcon: String? = null
    val title get() = jobTitle ?: selected?.name ?: "Texture Upscaler"
    val icon: Bitmap? get() = (if (jobTitle != null) jobIcon else selected?.icon?.path)?.let(::picture)
    val busy get() = current != null

    val scales = listOf(0, 2, 3, 4, 5, 6, 8, 10, 12)
    var devices = listOf<Pair<String, String>>()

    fun start(c: Context) {
        if (::ctx.isInitialized) return
        ctx = c.applicationContext
        presets = Presets(ctx)
        links = Links(ctx)
        library = Library(ctx)
        games = library.saved()
        listDevices()
        connect()
        rescan()
    }

    fun listen(f: () -> Unit) { listeners += f; f() }
    fun forget(f: () -> Unit) { listeners -= f }
    fun changed() = listeners.toList().forEach { it() }

    private val pictures = object : android.util.LruCache<String, Bitmap>(200) {}
    fun picture(path: String): Bitmap? = pictures[path] ?: BitmapFactory.decodeFile(path)?.also { pictures.put(path, it) }

    private var again = false
    fun rescan() {
        if (scanning) { again = true; return }
        scanning = true
        changed()
        thread {
            val r = runCatching { library.scan() }
            main.post {
                scanning = false
                r.onSuccess { games = it.first; unknown = it.second }
                pictures.evictAll()
                changed()
                if (again) { again = false; rescan() }
            }
        }
    }

    // ---------------------------------------------------------------- choices
    fun listDevices() {
        devices = listOf("auto" to "Auto (GPU or CPU, whichever is faster)", "gpu" to "GPU with the device's own driver") +
            (if (Drivers.supported) Drivers.list(ctx).map { "driver:${it.id}" to "GPU with ${it.label}" } else emptyList()) +
            ("cpu" to "CPU")
    }
    var device: String
        get() = prefs.getString("device", "auto")!!.takeIf { d -> devices.any { it.first == d } } ?: "auto"
        set(v) = prefs.edit().putString("device", v).apply()
    val targetIndex get() = prefs.getInt("target", presets.defaultTarget).coerceIn(presets.targets.indices)
    val scaleIndex get() = prefs.getInt("scale", 0).coerceIn(scales.indices)
    var small: Boolean
        get() = prefs.getBoolean("small", false)
        set(v) = prefs.edit().putBoolean("small", v).apply()
    fun factor(c: Console) = scales[scaleIndex].takeIf { it > 0 } ?: Presets.autoScale(c.height, presets.targets[targetIndex].height, small)
    fun styleOf(c: Console) = presets.style(prefs.getString("style:${c.id}", null)?.takeIf { s -> presets.styles.any { it.id == s } } ?: c.style)
    fun setStyle(c: Console, s: Style) = prefs.edit().putString("style:${c.id}", s.id).apply()

    // ---------------------------------------------------------------- the worker
    private var output: Uri? = null              // file the running job is writing
    private var service: Messenger? = null
    private var pending: Intent? = null           // sent, but the service has not picked it up yet
    private var sends = 0
    private var current: String? = null           // id of the running job
    private var tests: ArrayDeque<Pair<String, String>>? = null
    private val results = ArrayList<Triple<String, String, Float?>>()
    private val notes = ArrayList<String>()

    private val replies = Messenger(Handler(Looper.getMainLooper()) { m -> if (m.what == UpscaleService.STATE) show(m.data); true })
    private val link = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName, b: IBinder) {
            service = Messenger(b)
            tell(UpscaleService.HELLO)
            pending?.let { if (++sends > 4) lost() else ctx.startForegroundService(it) }
        }
        override fun onServiceDisconnected(n: ComponentName) {
            // With a job still pending this is the planned restart for another driver.
            val crashed = current != null && pending == null
            connect()
            if (crashed) lost()
        }
        override fun onBindingDied(n: ComponentName) = connect()
    }

    /** Binds afresh. Android's own reconnect waits up to minutes after repeated crashes. */
    private fun connect() {
        service = null
        runCatching { ctx.unbindService(link) }
        ctx.bindService(Intent(ctx, UpscaleService::class.java), link, Context.BIND_AUTO_CREATE)
    }

    private fun lost() {
        discard()
        ended(false, "The GPU driver crashed. Choose a different driver or the CPU in Settings.", null)
    }

    /** Deletes the half-written output of a job that did not finish. */
    private fun discard() {
        output?.let { runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, it) } }
    }

    private fun tell(what: Int) {
        runCatching { service?.send(Message.obtain(null, what).apply { replyTo = replies }) }
    }

    fun upscaleZip(input: Uri, name: String, out: Uri, c: Console) = run(Intent().putExtra("input", input).putExtra("output", out)
        .putExtra("title", name).putExtra("scale", factor(c)).putExtra("style", styleOf(c).id))

    /** Installs into the emulator, or writes a zip when [out] is given. */
    fun upscaleGame(g: Game, replace: Boolean, out: Uri? = null) {
        val c = presets.console(g.system)
        val e = Emulator.of(g.system)
        val i = Intent().putExtra("game", g.id).putExtra("title", g.name).putExtra("icon", g.icon?.path)
            .putExtra("scale", factor(c)).putExtra("style", styleOf(c).id).putExtra("replace", replace)
        if (g.system == "3ds" && g.file != null) i.putExtra("input", g.file)
        if (out != null) i.putExtra("output", out)
        if (out == null || g.system != "3ds") i.putExtra("emulator", e.id).putExtra("tree", links.tree(e))
        run(i)
    }

    private fun run(i: Intent) {
        if (busy) return
        i.setClass(ctx, UpscaleService::class.java)
        i.putExtra("small", small)
        if (!i.hasExtra("device")) i.putExtra("device", device)
        current = System.nanoTime().toString()
        @Suppress("DEPRECATION")
        output = i.getParcelableExtra("output")
        pending = i.putExtra("job", current).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        jobTitle = i.getStringExtra("title")
        jobIcon = i.getStringExtra("icon")
        done = 0; total = 0; before = null; after = null; beforeSize = ""
        text = "Starting..."; detail = ""; using = ""
        sends = 0
        if (service != null) ctx.startForegroundService(i) else connect()       // sent once it is connected
        changed()
    }

    fun cancel() {
        tests?.clear()
        if (service == null || pending != null) {               // the worker has not started it
            discard()
            return ended(false, "Cancelled.", null)
        }
        text = "Stopping..."
        tell(UpscaleService.CANCEL)
        changed()
    }

    fun startTests() {
        if (busy) return
        results.clear()
        notes.clear()
        tests = ArrayDeque(devices.filter { it.first != "auto" })
        nextTest()
    }

    private fun nextTest() {
        val t = tests?.firstOrNull()
        if (t != null) {
            run(Intent().putExtra("device", t.first))
            text = "Testing ${t.second}..."
            return changed()
        }
        tests = null
        val best = results.filter { it.third != null }.minByOrNull { it.third!! }
        if (best != null) device = best.first
        text = if (best != null) "Now using: ${best.second}" else "Nothing worked."
        detail = notes.joinToString("\n")
        using = ""
        changed()
    }

    private fun show(b: Bundle) {
        val phase = b.getString("phase")
        val job = b.getString("job")
        if (phase == "idle") return
        if (current == null && phase == "working") current = job       // the app was reopened during a job
        if (job != current) return
        pending = null
        when (phase) {
            "working" -> if (tests == null) {
                text = b.getString("text") ?: ""
                detail = b.getString("file") ?: ""
                using = b.getString("device").orEmpty().let { if (it.isEmpty()) "" else "Using $it" }
                b.getString("title")?.let { jobTitle = it; jobIcon = b.getString("icon") }
                total = b.getInt("total")
                done = b.getInt("done")
                b.getByteArray("before")?.let { before = bitmap(it); beforeSize = "${b.getInt("bw")}x${b.getInt("bh")}" }
                b.getByteArray("after")?.let { after = bitmap(it) }
                changed()
            }
            "done" -> ended(true, b.getString("text") ?: "", b)
            "failed" -> ended(false, b.getString("text") ?: "", b)
        }
    }

    private fun bitmap(a: ByteArray) = BitmapFactory.decodeByteArray(a, 0, a.size)

    private fun ended(ok: Boolean, message: String, b: Bundle?) {
        current = null
        pending = null
        output = null
        val t = tests
        if (t != null) {
            t.removeFirstOrNull()?.let { (id, label) ->
                val speed = if (ok) b?.getFloat("speed") else null
                results += Triple(id, label, speed)
                notes += "$label: " + if (speed != null) "%.0f ms per test tile".format(speed) else message
            }
            return nextTest()
        }
        text = message
        detail = b?.getString("file") ?: ""
        using = b?.getString("device").orEmpty().let { if (it.isEmpty()) "" else "Used $it" }
        if (ok) done = total
        changed()
        val problems = b?.getStringArrayList("problems").orEmpty()
        if (problems.isNotEmpty()) host?.problems(problems, b!!.getInt("problemCount") - problems.size)
    }
}
