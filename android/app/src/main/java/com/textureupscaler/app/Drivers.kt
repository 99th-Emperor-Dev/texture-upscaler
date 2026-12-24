package com.textureupscaler.app

import android.content.Context
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipInputStream

/** A custom Adreno (Turnip) driver, installed from the same zips Android emulators use. */
class Driver(val dir: File) {
    private val meta = JSONObject(File(dir, "meta.json").readText())
    val id: String get() = dir.name
    val library: String = File(meta.getString("libraryName")).name
    val label: String = listOf(meta.optString("name").ifBlank { dir.name }, meta.optString("driverVersion"))
        .filter { it.isNotBlank() }.joinToString(" ")
    val minApi: Int = meta.optInt("minApi", 0)
}

object Drivers {
    /** Only Snapdragon phones have this device node; other GPUs cannot run these drivers. */
    val supported get() = File("/dev/kgsl-3d0").exists() && Build.SUPPORTED_ABIS.first() == "arm64-v8a"

    private fun root(ctx: Context) = File(ctx.filesDir, "drivers").apply { mkdirs() }

    fun list(ctx: Context) = root(ctx).listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith(".") }
        .sortedBy { it.name }.mapNotNull { runCatching { Driver(it) }.getOrNull() }

    fun find(ctx: Context, id: String) = list(ctx).firstOrNull { it.id == id }

    fun remove(ctx: Context, id: String) { find(ctx, id)?.dir?.deleteRecursively() }

    fun install(ctx: Context, uri: Uri): Driver {
        val tmp = File(root(ctx), ".new").apply { deleteRecursively(); mkdirs() }
        try {
            var size = 0L
            ZipInputStream(ctx.contentResolver.openInputStream(uri) ?: error("The file could not be opened")).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (e.isDirectory) continue
                    // Flat by design: only the file name is used, so a zip cannot write elsewhere.
                    val name = File(e.name).name
                    if (name.isEmpty() || name == "." || name == "..") continue
                    File(tmp, name).outputStream().use { out ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val n = z.read(buf)
                            if (n < 0) break
                            size += n
                            check(size < 300_000_000) { "This zip is too big to be a GPU driver" }
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            check(File(tmp, "meta.json").exists()) { "This is not an Adreno driver zip (meta.json is missing)" }
            val d = runCatching { Driver(tmp) }.getOrElse { error("The driver's meta.json is damaged") }
            val lib = File(tmp, d.library)
            check(lib.exists()) { "The driver file ${d.library} is missing from the zip" }
            val head = ByteArray(20)
            lib.inputStream().use { it.read(head) }
            check(head[0] == 0x7f.toByte() && head[1] == 'E'.code.toByte() && head[4] == 2.toByte() && head[18] == 0xB7.toByte()) {
                "This driver is not made for 64-bit ARM phones"
            }
            check(d.minApi <= Build.VERSION.SDK_INT) { "This driver needs a newer Android version (API ${d.minApi})" }
            tmp.listFiles().orEmpty().forEach { it.setReadOnly() }
            val id = d.label.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_', '.').take(80).ifEmpty { "driver" }
            val dir = File(root(ctx), id)
            dir.deleteRecursively()
            check(tmp.renameTo(dir)) { "The driver could not be saved" }
            return Driver(dir)
        } finally {
            tmp.deleteRecursively()
        }
    }
}
