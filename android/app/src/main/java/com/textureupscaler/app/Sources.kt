package com.textureupscaler.app

import android.content.Context
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.nio.charset.Charset
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Either a decoded picture or the bytes of a file. */
class Item(val picture: Picture?, val data: ByteArray?)

interface Source : AutoCloseable {
    fun count(stopped: () -> Boolean): Int
    fun each(use: (String, () -> Item) -> Unit)
    override fun close() {}
}

interface Sink : AutoCloseable {
    fun has(name: String) = false
    /** packed: the data is already compressed. */
    fun put(name: String, data: ByteArray, packed: Boolean)
    /** Called once everything is in place. Returns a line to show. */
    fun finish(): String = ""
    override fun close() {}
}

class ZipSource(private val ctx: Context, private val input: Uri) : Source {
    private val local = File(ctx.cacheDir, "input.zip")
    private lateinit var zip: ZipFile
    private lateinit var entries: List<ZipEntry>

    override fun count(stopped: () -> Boolean): Int {
        (ctx.contentResolver.openInputStream(input) ?: error("The zip could not be opened")).use { i ->
            local.outputStream().use { o -> i.copyTo(o, 1 shl 20) }
        }
        zip = open(local)
        entries = zip.entries().asSequence().filter { !it.isDirectory }.distinctBy { it.name }.toList()
        if (entries.none { it.name.substringAfterLast('.', "").lowercase() in Pipeline.readable }) error("No images were found in this zip.")
        return entries.size
    }

    override fun each(use: (String, () -> Item) -> Unit) {
        for (e in entries) use(e.name) {
            try {
                Item(null, zip.getInputStream(e).use { it.readBytes() })
            } catch (x: ZipException) {
                error("This zip is damaged or has a password (${e.name}).")
            }
        }
    }

    override fun close() {
        if (::zip.isInitialized) zip.close()
        local.delete()
    }

    private fun open(f: File): ZipFile {
        // Names are never used as paths on this phone, so Android 14's strict name check is not needed.
        if (Build.VERSION.SDK_INT >= 34) dalvik.system.ZipPathValidator.clearCallback()
        return try {
            ZipFile(f)
        } catch (e: IllegalArgumentException) {
            ZipFile(f, Charset.forName("IBM437"))
        } catch (e: ZipException) {
            error("This file is not a working zip.")
        }
    }
}

/** The textures inside a 3DS game, read twice: once to count them, once to use them. */
class RomSource(private val ctx: Context, private val rom: Uri, private val looking: (Int, Int) -> Unit) : Source {
    private var total = 0

    // Big archives in compressed games are unpacked into a temporary file here.
    init { android.system.Os.setenv("TMPDIR", ctx.cacheDir.path, true) }

    private fun run(cb: Native.Found): Int = (ctx.contentResolver.openFileDescriptor(rom, "r") ?: error("The game file could not be opened"))
        .use { Native.extract(it.fd, cb) }

    override fun count(stopped: () -> Boolean): Int {
        val r = run(object : Native.Found {
            override fun texture(name: String, w: Int, h: Int, rgba: ByteArray): Boolean { total++; return !stopped() }
            override fun progress(percent: Int, found: Int): Boolean { looking(percent, found); return !stopped() }
        })
        if (stopped()) return 0
        if (r < 0) error(Native.extractError(r))
        if (total == 0) error("No textures in a known format were found in this game.")
        return total
    }

    override fun each(use: (String, () -> Item) -> Unit) {
        val r = run(object : Native.Found {
            override fun texture(name: String, w: Int, h: Int, rgba: ByteArray): Boolean {
                use(name) { Item(Picture(w, h, rgba, (3 until rgba.size step 4).any { rgba[it].toInt() != -1 }), null) }
                return true
            }
            override fun progress(percent: Int, found: Int) = true
        })
        if (r < 0) error(Native.extractError(r))
    }
}

/** Textures an emulator recorded while the game was played. */
class DumpSource(private val folder: Folder, private val emulator: Emulator) : Source {
    private var items = emptyList<Pair<Folder, Folder.Item>>()

    override fun count(stopped: () -> Boolean): Int {
        fun walk(f: Folder): List<Pair<Folder, Folder.Item>> = f.list().flatMap { i ->
            if (i.dir) walk(f.open(i)) else if (emulator.usable(i.name) && i.size > 0) listOf(f to i) else emptyList()
        }
        items = walk(folder).distinctBy { it.second.name }
        if (items.isEmpty()) error("${emulator.label} has not recorded any textures for this game yet.")
        return items.size
    }

    override fun each(use: (String, () -> Item) -> Unit) = items.forEach { (f, i) -> use(i.name) { Item(null, f.read(i)) } }
}

class ZipSink(ctx: Context, output: Uri, private val prefix: String = "") : Sink {
    private val out = ZipOutputStream((ctx.contentResolver.openOutputStream(output, "wt")
        ?: error("The output file could not be opened")).buffered(1 shl 20))

    override fun put(name: String, data: ByteArray, packed: Boolean) {
        // Never change the compression level between entries: Android then writes broken zips.
        out.putNextEntry(ZipEntry(prefix + name).apply {
            if (packed) {
                method = ZipEntry.STORED
                size = data.size.toLong()
                crc = CRC32().apply { update(data) }.value
            }
        })
        out.write(data)
        out.closeEntry()
    }

    override fun finish(): String { out.close(); return "" }
    override fun close() { runCatching { out.close() } }
}

/** Puts textures where the emulator looks for them, in the form it expects. */
class EmulatorSink(private val root: Folder, private val e: Emulator, private val game: String, title: String,
                   settings: String, replace: Boolean) : Sink {
    companion object {
        const val MARK = "texture-upscaler.json"

        /** True when the game already has a pack that this app did not make. */
        fun occupied(root: Folder, e: Emulator, game: String): Boolean {
            val l = root.find(e.loadPath(game))?.list().orEmpty()
            return l.none { it.name == MARK } && l.any { !(e.id == "ppsspp" && (it.name in setOf("new", "textures.ini", ".nomedia"))) && !it.name.startsWith(".") }
        }

        fun pack(title: String) = JSONObject().put("author", "Texture Upscaler").put("version", "1.0")
            .put("description", "Upscaled textures for $title")
            .put("options", JSONObject().put("skip_mipmap", true).put("flip_png_files", true).put("use_new_hash", true))
            .put("textures", JSONObject()).toString(2).toByteArray()
    }

    private val dir: Folder
    private val old = HashMap<String, Folder.Item>()
    private val keep = HashSet<String>()

    init {
        val path = e.loadPath(game)
        if (occupied(root, e, game)) {
            check(replace) { "This game already has a texture pack." }
            moveAside(path)
        }
        dir = root.make(path)
        val items = dir.list()
        items.filter { !it.dir }.associateByTo(old) { it.name }
        // Continue a run that was stopped, but only if it used the same choices.
        val mark = old[MARK]
        val same = mark != null && runCatching { JSONObject(dir.read(mark).toString(Charsets.UTF_8)).getString("settings") == settings }.getOrDefault(false)
        if (same) {
            val pics = items.filter { it.name.endsWith(".png", true) && it.size > 0 }.sortedBy { it.time }
            pics.dropLast(3).mapTo(keep) { it.name }           // the last ones may be cut off
        }
        dir.write(MARK, JSONObject().put("settings", settings).toString().toByteArray(), mark)
        if (e.id == "azahar") dir.write("pack.json", pack(title), old["pack.json"])
    }

    private fun moveAside(path: String) {
        val parent = root.find(path.substringBeforeLast('/'))!!
        val name = path.substringAfterLast('/')
        val names = parent.list().map { it.name.lowercase() }
        val free = generateSequence(1) { it + 1 }.map { if (it == 1) "$name backup" else "$name backup $it" }.first { it.lowercase() !in names }
        val was = parent.item(name)!!
        val inside = parent.open(was)
        val dumps = if (e.id == "ppsspp") inside.item("new") else null
        parent.rename(was, free)
        if (dumps != null) {                                   // PPSSPP keeps its recordings inside the pack
            val moved = parent.find(free)!!
            val new = parent.make("$name/new")
            moved.find("new")?.let { m -> m.list().filter { !it.dir }.forEach { new.write(it.name, m.read(it)) } }
        }
    }

    override fun has(name: String) = name in keep
    override fun put(name: String, data: ByteArray, packed: Boolean) = dir.write(name, data, old[name])

    override fun finish(): String {
        val on = runCatching { e.switch(root, record = false, enable = true, game = game) }.getOrDefault(false)
        return "Installed in ${e.label}. " + if (on) "Restart ${e.label} if it is open."
            else "Turn on \"${e.useName}\" in ${e.label}'s graphics settings."
    }
}
