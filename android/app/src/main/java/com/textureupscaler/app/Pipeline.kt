package com.textureupscaler.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future

class Picture(val w: Int, val h: Int, val rgba: ByteArray, val alpha: Boolean)
class Cancelled : Exception()
class Result(val upscaled: Int, val copied: Int, val skipped: Int, val problems: List<String>)

/** Upscales every image from a source into a sink. Everything else is copied as it is. */
class Pipeline(private val style: Style, private val fast: Style, private val scale: Int, private val small: Boolean) {
    @Volatile var cancelled = false

    private val unreadable = setOf("dds", "tif", "tiff")
    private val maxSide = 4096                    // keeps big textures inside phone memory

    companion object { val readable = setOf("png", "jpg", "jpeg", "webp", "bmp", "tga") }

    private class Waiting(val name: String, val before: Picture, val handle: Long, val data: Future<ByteArray>)

    /** total: what source.count returned. */
    fun run(source: Source, total: Int, sink: Sink, progress: (Int, Int, String, Picture?, Long) -> Unit): Result {
        val pool = Executors.newFixedThreadPool(2)
        val waiting = ArrayDeque<Waiting>()
        val problems = ArrayList<String>()
        var upscaled = 0
        var copied = 0
        var skipped = 0
        var done = 0
        try {
            fun flush(limit: Int) {
                while (waiting.size > limit) {
                    val w = waiting.first()
                    val data = w.data.get()
                    sink.put(w.name, data, ext(w.name) !in setOf("tga", "bmp"))
                    progress(++done, total, w.name, w.before, w.handle)
                    waiting.removeFirst()
                    Native.free(w.handle)
                }
            }
            source.each { name, read ->
                if (cancelled) throw Cancelled()
                if (sink.has(name)) { skipped++; done++; return@each }
                val ext = ext(name)
                val item = read()
                val pic = item.picture ?: if (ext in readable) runCatching { decode(item.data!!, ext) }.getOrNull() else null
                if (pic == null) {
                    if (ext in readable) problems += "$name: could not be read, copied unchanged"
                    if (ext in unreadable) problems += "$name: .$ext only works in the PC app, copied unchanged"
                    flush(0)
                    sink.put(name, item.data!!, false)
                    copied++
                    progress(++done, total, name, null, 0)
                    return@each
                }
                val s = minOf(scale, maxOf(1, maxSide / maxOf(pic.w, pic.h)))
                if (s != scale) problems += "$name: already large, upscaled ${s}x instead of ${scale}x"
                val h = Native.upscale(pic.rgba, pic.w, pic.h, s, style.scales, style.models, fast.scales, fast.models)
                if (h == 0L) throw if (cancelled) Cancelled() else IllegalStateException(Native.error())
                waiting += Waiting(name, pic, h, pool.submit(Callable { encode(h, pic.w * s, pic.h * s, pic.alpha, ext) }))
                upscaled++
                flush(2)
            }
            flush(0)
            return Result(upscaled, copied, skipped, problems)
        } finally {
            pool.shutdown()
            waiting.forEach { w -> runCatching { w.data.get() }; Native.free(w.handle) }
        }
    }

    private fun ext(name: String) = name.substringAfterLast('/').substringAfterLast('.', "").lowercase()

    private fun decode(data: ByteArray, ext: String): Picture {
        if (ext == "tga") return decodeTga(data)
        val o = BitmapFactory.Options().apply {
            inPremultiplied = false                // keep colours under transparent pixels exact
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
        }
        val b = BitmapFactory.decodeByteArray(data, 0, data.size, o) ?: error("unreadable")
        val rgba = ByteArray(b.width * b.height * 4)
        b.copyPixelsToBuffer(ByteBuffer.wrap(rgba))
        return Picture(b.width, b.height, rgba, b.hasAlpha()).also { b.recycle() }
    }

    private fun decodeTga(d: ByteArray): Picture {
        fun u(i: Int) = d[i].toInt() and 255
        fun u16(i: Int) = u(i) or (u(i + 1) shl 8)
        val type = u(2)
        val w = u16(12)
        val h = u16(14)
        val bits = u(16)
        val kind = type and 7
        require(type in setOf(1, 2, 3, 9, 10, 11) && w > 0 && h > 0)
        val mapStart = 18 + u(0)
        val mapBytes = (u(7) + 7) / 8
        var p = mapStart + if (u(1) == 1) u16(5) * mapBytes else 0
        val bytes = (bits + 7) / 8
        val out = ByteArray(w * h * 4)
        val hasAlpha = kind != 3 && (if (kind == 1) u(7) else bits) == 32
        val px = ByteArray(4)

        fun colour(at: Int, n: Int) {
            when (n) {
                1 -> { px[0] = d[at]; px[1] = d[at]; px[2] = d[at]; px[3] = -1 }
                2 -> {
                    val v = u16(at)
                    fun five(x: Int) = ((x and 31) * 255 / 31).toByte()
                    px[0] = five(v shr 10); px[1] = five(v shr 5); px[2] = five(v); px[3] = -1
                }
                else -> { px[0] = d[at + 2]; px[1] = d[at + 1]; px[2] = d[at]; px[3] = if (n == 4) d[at + 3] else -1 }
            }
        }
        fun read(at: Int) {
            if (kind == 1) colour(mapStart + ((if (bytes == 2) u16(at) else u(at)) - u16(3)) * mapBytes, mapBytes)
            else colour(at, bytes)
        }
        var i = 0
        fun store() {
            val x = i % w
            val y = i / w
            val xx = if (u(17) and 0x10 != 0) w - 1 - x else x
            val yy = if (u(17) and 0x20 != 0) y else h - 1 - y
            px.copyInto(out, (yy * w + xx) * 4)
            i++
        }
        while (i < w * h) {
            if (type >= 9) {
                val c = u(p++)
                val n = (c and 127) + 1
                if (c and 128 != 0) { read(p); p += bytes; repeat(n) { if (i < w * h) store() } }
                else repeat(n) { if (i < w * h) { read(p); p += bytes; store() } }
            } else { read(p); p += bytes; store() }
        }
        return Picture(w, h, out, hasAlpha)
    }

    private fun encode(handle: Long, w: Int, h: Int, alpha: Boolean, ext: String): ByteArray {
        val format = when (ext) { "tga" -> 1; "bmp" -> 2; "png" -> 0; else -> 3 }
        val data = Native.encode(handle, format, alpha, small) ?: throw OutOfMemoryError()
        check(data.isNotEmpty()) { "A picture could not be saved" }
        if (format != 3) return data
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        b.isPremultiplied = false
        b.setHasAlpha(alpha && ext == "webp")
        b.copyPixelsFromBuffer(ByteBuffer.wrap(data))
        @Suppress("DEPRECATION")
        val f = when {
            ext != "webp" -> Bitmap.CompressFormat.JPEG
            Build.VERSION.SDK_INT >= 30 -> Bitmap.CompressFormat.WEBP_LOSSLESS
            else -> Bitmap.CompressFormat.WEBP
        }
        return ByteArrayOutputStream().also { b.compress(f, if (ext == "webp") 100 else 95, it); b.recycle() }.toByteArray()
    }
}
