package com.textureupscaler.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.Inflater

/** file is null for games only known from an emulator's texture folder. */
class Game(val system: String, val id: String, val name: String, val file: Uri?, val icon: File?) {
    val key get() = "$system:$id"
}

/** Finds games in the user's folders and works out the ID their emulator uses. */
class Library(private val ctx: Context) {
    private val index = File(ctx.filesDir, "library.json")
    private val icons = File(ctx.filesDir, "icons").apply { mkdirs() }
    private val types = setOf("3ds", "cci", "cxi", "app", "cia", "iso", "gcm", "rvz", "wia", "wbfs", "ciso", "cso", "bin", "img",
        "zcci", "zcxi", "zcia", "chd", "nds", "gba")
    private val threeDs = setOf("3ds", "cci", "cxi", "app", "cia", "zcci", "zcxi", "zcia")

    fun saved(): List<Game> = runCatching {
        val a = JSONArray(index.readText())
        (0 until a.length()).map { game(a.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    private fun game(o: JSONObject) = Game(o.getString("system"), o.getString("id"), o.getString("name"),
        o.optString("file").takeIf { it.isNotEmpty() }?.let(Uri::parse), File(icons, "${o.getString("id")}.png").takeIf { it.exists() })

    /** Returns the games and how many files could not be recognised. */
    fun scan(): Pair<List<Game>, Int> {
        val links = Links(ctx)
        val found = LinkedHashMap<String, Game>()
        var unknown = 0
        fun walk(f: Folder, depth: Int) {
            for (i in runCatching { f.list() }.getOrDefault(emptyList())) {
                if (i.dir) { if (depth < 4) walk(f.open(i), depth + 1); continue }
                if (i.name.substringAfterLast('.', "").lowercase() !in types || i.size < 1 shl 16) continue
                val g = runCatching { identify(f.uri(i.id), i.name) }.getOrNull()
                if (g == null) unknown++ else found.putIfAbsent(g.key, g)
            }
        }
        for (t in links.games) walk(Folder(ctx, Uri.parse(t)), 0)
        for (e in Emulator.all) {
            val root = links.tree(e)?.let { runCatching { e.root(ctx, it) }.getOrNull() } ?: continue
            val dumps = e.dump.substringBefore("/{id}")
            for (i in runCatching { root.find(dumps)?.list() }.getOrNull().orEmpty()) {
                if (!i.dir || !Regex("[A-Za-z0-9-]{3,20}").matches(i.name)) continue
                if (found.values.any { it.system in e.systems && it.id == i.name }) continue
                if (root.find(e.dumpPath(i.name))?.list().orEmpty().none { e.usable(it.name) }) continue
                val g = Game(e.systems[0], i.name, i.name, null, null)
                found.putIfAbsent(g.key, g)
            }
        }
        val list = found.values.sortedWith(compareBy({ !Emulator.has(it.system) }, { it.name.lowercase() }))
        val json = JSONArray()
        for (g in list) json.put(JSONObject().put("system", g.system).put("id", g.id).put("name", g.name).put("file", g.file?.toString() ?: ""))
        index.writeText(json.toString())
        return list to unknown
    }

    private fun title(file: String) = file.substringBeforeLast('.').replace(Regex("\\s*[(\\[][^)\\]]*[)\\]]"), "")
        .replace(Regex("-decrypted$|^\\d{4} - "), "").replace('_', ' ').trim().ifEmpty { file }

    private fun identify(u: Uri, name: String): Game? {
        val pfd = ctx.contentResolver.openFileDescriptor(u, "r") ?: return null
        pfd.use { p ->
            val ext = name.substringAfterLast('.').lowercase()
            if (ext in threeDs) return threeDs(p, u, name)
            if (ext == "chd") return chd(p, u, name)
            FileInputStream(p.fileDescriptor).channel.let { ch ->
                if (ext == "nds") return ds(ch, u, name)
                if (ext == "gba") return gba(ch, u, name)
                gamecube(ch)?.let { (s, id) -> return Game(s, id, title(name), u, null) }
                return disc(sectors(ch), u, name)
            }
        }
    }

    private fun threeDs(p: ParcelFileDescriptor, u: Uri, name: String): Game? {
        val d = Native.gameInfo(p.fd)
        val end = d.indexOf(0)
        val (code, id, label) = String(d, 0, end, Charsets.UTF_8).split('\n', limit = 3)
        if (code != "0" || !id.startsWith("00040000")) return null          // updates and DLC are not games
        var icon: File? = null
        if (d.size > end + 1) {
            val b = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
            b.copyPixelsFromBuffer(ByteBuffer.wrap(d, end + 1, 48 * 48 * 4).slice())
            icon = File(icons, "$id.png").also { f -> f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        }
        return Game("3ds", id, label.replace('\n', ' ').trim().ifEmpty { title(name) }, u, icon)
    }

    private fun FileChannel.at(pos: Long, n: Int): ByteArray {
        val b = ByteBuffer.allocate(n)
        while (b.hasRemaining()) { val r = read(b, pos + b.position()); if (r <= 0) break }
        return b.array()
    }
    private fun ByteArray.le(o: Int) = (0..3).fold(0L) { v, k -> v or ((this[o + k].toLong() and 255) shl (8 * k)) }
    private fun ByteArray.be(o: Int) = (0..3).fold(0L) { v, k -> (v shl 8) or (this[o + k].toLong() and 255) }

    private fun gamecube(ch: FileChannel): Pair<String, String>? {
        // plain image, RVZ/WIA, WBFS, CISO: the disc header sits at a different place in each
        for (at in longArrayOf(0, 0x58, 0x200, 0x8000)) {
            val h = ch.at(at, 0x20)
            val id = String(h, 0, 6, Charsets.ISO_8859_1)
            if (!Regex("[A-Z0-9]{6}").matches(id)) continue
            if (h.be(0x1C) == 0xC2339F3DL) return "gc" to id
            if (h.be(0x18) == 0x5D1C9EA3L) return "wii" to id
        }
        return null
    }

    /** Changed copies of a DS or GBA game share its code, so the file name is part of the ID. */
    private fun cartridge(code: String, name: String) = "$code-%08x".format(name.hashCode())

    private fun ds(ch: FileChannel, u: Uri, name: String): Game? {
        val h = ch.at(0, 0x200)
        if (h[0x15C].toInt() != 0x56 || h[0x15D].toInt() and 255 != 0xCF) return null       // checksum of the logo
        val id = cartridge(String(h, 12, 4, Charsets.ISO_8859_1).filter { it in 'A'..'Z' || it in '0'..'9' }, name)
        val b = ch.at(h.le(0x68), 0x240)
        val px = IntArray(32 * 32) { i ->
            val x = i % 32; val y = i / 32
            val at = (y / 8 * 4 + x / 8) * 64 + y % 8 * 8 + x % 8
            val c = b[0x20 + at / 2].toInt() shr (at % 2 * 4) and 15
            val v = (b[0x220 + c * 2].toInt() and 255) or (b[0x221 + c * 2].toInt() and 255 shl 8)
            fun five(s: Int) = (v shr s and 31) * 255 / 31
            if (c == 0) 0 else (255 shl 24) or (five(0) shl 16) or (five(5) shl 8) or five(10)
        }
        val icon = if (h.le(0x68) == 0L || px.all { it == 0 }) null else File(icons, "$id.png").also { f ->
            f.outputStream().use { Bitmap.createBitmap(px, 32, 32, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        return Game("nds", id, title(name), u, icon)
    }

    private fun gba(ch: FileChannel, u: Uri, name: String): Game? {
        val h = ch.at(0, 0xC0)
        if (h[0xB2].toInt() and 255 != 0x96) return null
        return Game("gba", cartridge(String(h, 0xAC, 4, Charsets.ISO_8859_1).filter { it in 'A'..'Z' || it in '0'..'9' }, name), title(name), u, null)
    }

    private fun chd(p: ParcelFileDescriptor, u: Uri, name: String): Game? {
        val h = Native.chdOpen(p.fd)
        if (h == 0L) return null
        try {
            if (Native.chdUnit(h) != 2448) return disc({ n -> Native.chdRead(h, n * 2048, 2048) }, u, name)
            // Where the data starts inside a raw sector depends on the disc's mode.
            val skip = intArrayOf(24, 16, 0, 8).firstOrNull { String(Native.chdRead(h, 16L * 2448 + it + 1, 5), Charsets.ISO_8859_1) == "CD001" } ?: return null
            return disc({ n -> Native.chdRead(h, n * 2448 + skip, 2048) }, u, name)
        } finally {
            Native.chdClose(h)
        }
    }

    private fun sectors(ch: FileChannel): (Long) -> ByteArray {
        val head = ch.at(0, 24)
        return when {
            String(head, 0, 4, Charsets.ISO_8859_1) == "CISO" -> { n -> cso(ch, head, n) }
            head[0].toInt() == 0 && (1..10).all { head[it].toInt() == -1 } -> {      // raw CD image
                val skip = if (head[15].toInt() == 2) 24 else 16
                ({ n -> ch.at(n * 2352 + skip, 2048) })
            }
            else -> { n -> ch.at(n * 2048, 2048) }
        }
    }

    /** PlayStation 1, 2 and PSP discs: a normal ISO 9660 file system. */
    private fun disc(sector: (Long) -> ByteArray, u: Uri, name: String): Game? {
        val pvd = sector(16)
        if (String(pvd, 1, 5, Charsets.ISO_8859_1) != "CD001") return null
        fun entry(dir: ByteArray, o: Int, want: String): ByteArray? {
            var at = dir.le(o + 2)
            var left = dir.le(o + 10).coerceAtMost(1 shl 18)
            while (left > 0) {
                val s = sector(at++)
                left -= 2048
                var p = 0
                while (p < 2000 && s[p].toInt() != 0) {
                    val n = s[p + 32].toInt() and 255
                    if (p + 33 + n <= 2048 && String(s, p + 33, n, Charsets.ISO_8859_1).substringBefore(';').equals(want, true))
                        return s.copyOfRange(p, p + 33 + n)
                    p += s[p].toInt() and 255
                }
            }
            return null
        }
        fun data(e: ByteArray, max: Int): ByteArray {
            val size = e.le(10).coerceAtMost(max.toLong()).toInt()
            val out = ByteArray(size)
            for (k in 0 until (size + 2047) / 2048) sector(e.le(2) + k).copyInto(out, k * 2048, 0, minOf(2048, size - k * 2048))
            return out
        }
        val root = pvd.copyOfRange(156, 190)
        entry(root, 0, "SYSTEM.CNF")?.let { e ->
            val m = Regex("(BOOT2?)\\s*=\\s*cdrom0?:\\\\*(?:[^;\\s]*\\\\)?([A-Za-z]{4})[_-]?([0-9]{3})[._]?([0-9]{2})", RegexOption.IGNORE_CASE)
                .find(String(data(e, 4096), Charsets.ISO_8859_1)) ?: return null
            val (boot, a, b, c) = m.destructured
            return Game(if (boot.equals("BOOT2", true)) "ps2" else "ps1", "${a.uppercase()}-$b$c", title(name), u, null)
        }
        val psp = entry(root, 0, "PSP_GAME") ?: return null
        val sfo = data(entry(psp, 0, "PARAM.SFO") ?: return null, 1 shl 16)
        val values = HashMap<String, String>()
        for (k in 0 until sfo.le(16).toInt()) {
            val o = 20 + k * 16
            fun text(at: Int) = String(sfo, at, (at until sfo.size).first { sfo[it].toInt() == 0 } - at, Charsets.UTF_8)
            val key = text((sfo.le(8) + (sfo.le(o) and 0xFFFF)).toInt())
            if (key == "DISC_ID" || key == "TITLE") values[key] = text((sfo.le(12) + sfo.le(o + 12)).toInt())
        }
        val id = values["DISC_ID"] ?: return null
        val icon = entry(psp, 0, "ICON0.PNG")?.let { e ->
            val d = data(e, 1 shl 20)
            if (BitmapFactory.decodeByteArray(d, 0, d.size) != null) File(icons, "$id.png").apply { writeBytes(d) } else null
        }
        return Game("psp", id, values["TITLE"]?.replace('\n', ' ') ?: title(name), u, icon)
    }

    private fun cso(ch: FileChannel, head: ByteArray, n: Long): ByteArray {
        val block = head.le(16).toInt()
        require(block in 2048..65536 && block % 2048 == 0)
        val shift = head[21].toInt()
        val k = n * 2048 / block
        val t = ch.at(24 + k * 4, 8)
        val a = (t.le(0) and 0x7FFFFFFF) shl shift
        val b = (t.le(4) and 0x7FFFFFFF) shl shift
        val raw = ch.at(a, (b - a).toInt().coerceIn(0, block + 4096))
        val out = if (t.le(0) and 0x80000000L != 0L) raw.copyOf(block) else ByteArray(block).also {
            Inflater(true).run { setInput(raw); inflate(it); end() }
        }
        val o = (n * 2048 % block).toInt()
        return out.copyOfRange(o, o + 2048)
    }
}
