package com.textureupscaler.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.graphics.Bitmap
import android.os.Bundle
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.Process
import android.os.RemoteException
import android.provider.DocumentsContract
import java.io.ByteArrayOutputStream
import kotlin.concurrent.thread

/**
 * Does the work in its own process. One process can only ever load one GPU driver, so when a job
 * asks for a different one, this process ends and the app sends the job again to a fresh one.
 */
class UpscaleService : Service() {
    companion object {
        const val HELLO = 1
        const val CANCEL = 2
        const val STATE = 3
    }

    private val main = Handler(Looper.getMainLooper())
    private var client: Messenger? = null
    private var state = Bundle().apply { putString("phase", "idle") }
    private var ready: String? = null             // the processor choice this process was set up for
    @Volatile private var busy = false
    @Volatile private var pipeline: Pipeline? = null
    @Volatile private var stop = false

    private val incoming = Messenger(Handler(Looper.getMainLooper()) { m ->
        when (m.what) {
            HELLO -> { client = m.replyTo; push() }
            CANCEL -> { stop = true; pipeline?.cancelled = true; if (busy) Native.cancel(true) }
        }
        true
    })

    override fun onBind(i: Intent): IBinder = incoming.binder

    private fun push() {
        val c = client ?: return
        fun send(b: Bundle) = c.send(Message.obtain(null, STATE).apply { data = b })
        try {
            send(Bundle(state))
        } catch (e: DeadObjectException) {
            client = null
        } catch (e: RemoteException) {
            // Too much waiting to be delivered. Try without pictures, then again a little later.
            runCatching { send(Bundle(state).apply { remove("before"); remove("after") }) }.onFailure { main.postDelayed({ push() }, 300) }
        }
    }

    /** Previews travel as PNG: raw pixels can go over Android's message size limit. */
    private fun png(a: IntArray): ByteArray {
        val b = Bitmap.createBitmap(a, 2, a[0], a[0], a[1], Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it); b.recycle() }.toByteArray()
    }

    private fun set(phase: String, fill: Bundle.() -> Unit = {}) {
        val b = Bundle().apply { putString("phase", phase); fill() }
        main.post { state = b; push() }
    }

    private fun note(text: String, done: Int = 0, total: Int = 0): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("work", "Upscaling", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "work").setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Texture Upscaler").setContentText(text).setContentIntent(open)
            .setOngoing(total > 0).setOnlyAlertOnce(true).setProgress(total, done, false).build()
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        val n = note("Starting...")
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(1, n)
        if (busy) return START_NOT_STICKY
        val device = i?.getStringExtra("device")
        if (device == null) { finish(); return START_NOT_STICKY }
        if (ready != null && ready != device) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            main.postDelayed({ Process.killProcess(Process.myPid()) }, 200)
            return START_NOT_STICKY
        }
        busy = true
        stop = false
        val job = i.getStringExtra("job")
        set("working") { putString("job", job); putString("text", "Getting the processor ready...") }
        thread(name = "upscale") { work(i, device, job) }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun work(i: Intent, device: String, job: String?) {
        val output = i.getParcelableExtra<Uri>("output")
        val title = i.getStringExtra("title")
        val gameId = i.getStringExtra("game")
        val emulator = i.getStringExtra("emulator")?.let(Emulator::byId)
        fun Bundle.about() { putString("job", job); putString("title", title); putString("icon", i.getStringExtra("icon")) }
        val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "upscaler:work")
        lock.acquire(6 * 60 * 60 * 1000L)
        var saved = false
        var installing = false
        try {
            val presets = Presets(this)
            val style = i.getStringExtra("style")?.let(presets::style)
            Native.cancel(false)
            if (ready == null && (style == null || style.models.isNotEmpty())) prepare(device)
            if (style == null) {
                set("done") { putString("job", job); putString("device", Native.device()); putFloat("speed", Native.speed()) }
                return
            }
            val scale = i.getIntExtra("scale", 2)
            val small = i.getBooleanExtra("small", false)
            val p = Pipeline(style, presets.style("fast"), scale, small)
            pipeline = p
            if (stop) throw Cancelled()
            val input = i.getParcelableExtra<Uri>("input")
            val root = emulator?.let { e ->
                i.getParcelableExtra<Uri>("tree")?.let { t -> runCatching { e.root(this, t) }.getOrNull() } ?: error("${e.label}'s folder is no longer reachable. Link it again in Settings.")
            }
            var looked = 0L
            val source = when {
                input == null -> DumpSource(root!!.find(emulator.dumpPath(gameId!!)) ?: error("${emulator.label} has not recorded any textures for this game yet."), emulator)
                gameId == null -> ZipSource(this, input)
                else -> RomSource(this, input) { percent, found ->
                    if (System.currentTimeMillis() - looked > 300) {
                        looked = System.currentTimeMillis()
                        set("working") { about(); putString("text", "Looking for textures in the game: $percent%"); putString("file", "$found found so far") }
                    }
                }
            }
            val start = System.currentTimeMillis()
            var begun = 0L
            var before0 = 0
            var shown = 0L
            val name = if (style.models.isEmpty()) "" else Native.device()
            var ending = ""
            val step = { done: Int, total: Int, file: String, before: Picture?, after: Long ->
                val now = System.currentTimeMillis()
                if (begun == 0L) { begun = now; before0 = done }
                if (now - shown > 400 || done == total) {
                    shown = now
                    val left = if (done == before0) 0 else (now - begun) * (total - done) / (done - before0) / 1000
                    set("working") {
                        about(); putInt("done", done); putInt("total", total)
                        putString("text", "$done of $total" + if (done > before0) ", about ${clock(left)} left" else ""); putString("file", file)
                        putString("device", name)
                        if (before != null) {
                            putByteArray("before", png(argb(before))); putInt("bw", before.w); putInt("bh", before.h)
                            putByteArray("after", png(Native.thumb(after, 192)))
                        }
                    }
                    getSystemService(NotificationManager::class.java).notify(1, note("$done of $total", done, total))
                }
            }
            val r = source.use {
                // Look first: the emulator's folder is only made, and an old pack only moved, when there is something to install.
                var total = source.count { p.cancelled }
                if (p.cancelled) throw Cancelled()
                val sink = when {
                    root != null && output == null -> EmulatorSink(root, emulator, gameId!!, title ?: gameId, "$scale ${style.id}" + if (small) " small" else "", i.getBooleanExtra("replace", false))
                    gameId != null -> ZipSink(this, output!!, "$gameId/").also { it.put("pack.json", EmulatorSink.pack(title ?: gameId), false) }
                    else -> ZipSink(this, output!!)
                }
                installing = output == null
                if (source is DumpSource) total = source.count { p.cancelled }       // moving an old PPSSPP pack moves these too
                sink.use { s -> p.run(source, total, s, step).also { ending = s.finish() } }
            }
            saved = true
            set("done") {
                about(); putString("device", name)
                putString("text", "Done in ${clock((System.currentTimeMillis() - start) / 1000)}. ${r.upscaled} upscaled" +
                    (if (r.skipped > 0) ", ${r.skipped} were already done" else "") +
                    (if (gameId == null) ", ${r.copied} other files copied." else "."))
                putString("file", ending)
                putStringArrayList("problems", ArrayList(r.problems.take(30)))
                putInt("problemCount", r.problems.size)
            }
        } catch (e: Cancelled) {
            set("failed") { putString("job", job); about(); putString("text", if (installing) "Stopped. Start it again to continue from here." else "Cancelled. No file was saved.") }
        } catch (e: OutOfMemoryError) {
            set("failed") { about(); putString("text", "Not enough memory. Try a smaller upscale amount.") }
        } catch (e: Throwable) {
            set("failed") { about()
                putString("text", if ("ENOSPC" in e.toString()) "The storage is full. Free some space, then start again." else e.message ?: e.javaClass.simpleName) }
        } finally {
            if (!saved && output != null) runCatching { DocumentsContract.deleteDocument(contentResolver, output) }
            pipeline = null
            lock.release()
            main.post { busy = false; finish() }
        }
    }

    private fun prepare(device: String) {
        // Set first: even a failed attempt leaves its driver loaded in this process.
        main.post { ready = device }
        val d = if (device.startsWith("driver:"))
            Drivers.find(this, device.removePrefix("driver:")) ?: error("That driver is no longer installed") else null
        val mode = when (device) { "cpu" -> Native.CPU; "auto" -> Native.AUTO; else -> Native.GPU }
        if (!Native.init(assets, mode, d?.let { it.dir.path + "/" }, d?.library, applicationInfo.nativeLibraryDir, cacheDir.path + "/")) {
            val why = Native.error()
            main.post { ready = "failed" }         // the next job gets a fresh process
            error(why)
        }
    }

    private fun finish() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // Android 15 limits background work of this kind to 6 hours a day.
    override fun onTimeout(startId: Int, fgsType: Int) { pipeline?.cancelled = true; Native.cancel(true); finish() }

    private fun argb(p: Picture): IntArray {
        val k = maxOf(1, (maxOf(p.w, p.h) + 191) / 192)
        val w = maxOf(1, p.w / k)
        val h = maxOf(1, p.h / k)
        val o = IntArray(2 + w * h)
        o[0] = w; o[1] = h
        for (y in 0 until h) for (x in 0 until w) {
            val a = (y * k * p.w + x * k) * 4
            fun b(c: Int) = p.rgba[a + c].toInt() and 255
            o[2 + y * w + x] = (b(3) shl 24) or (b(0) shl 16) or (b(1) shl 8) or b(2)
        }
        return o
    }

    private fun clock(s: Long) = if (s >= 3600) "${s / 3600}h ${s % 3600 / 60}m" else if (s >= 60) "${s / 60}m ${s % 60}s" else "${s}s"
}
