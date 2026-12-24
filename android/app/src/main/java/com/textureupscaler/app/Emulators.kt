package com.textureupscaler.app

import android.content.Context
import android.net.Uri

/**
 * How one emulator stores texture packs. Paths start at its data folder; {id} is the game.
 * The rules were read from each emulator's own source code.
 */
class Emulator(
    val id: String, val label: String, val systems: List<String>, val hint: String,
    private val marks: List<String>,               // folders found in its data folder
    val textures: String,                          // folder holding one folder per game
    val load: String, val dump: String,            // inside textures' parent, see paths below
    private val settings: List<String>, private val section: String,
    private val useKey: String, private val recordKey: String, private val on: String,
    val useName: String, val recordName: String,
    private val skip: Regex,                       // recorded files that must not be upscaled
    private val perGame: String? = null,           // folder of per-game settings that overrule the main ones
) {
    fun loadPath(game: String) = load.replace("{id}", game)
    fun dumpPath(game: String) = dump.replace("{id}", game)
    fun usable(name: String) = name.endsWith(".png", true) && !skip.containsMatchIn(name)

    /** The data folder, also when the user picked the folder above it. */
    fun root(ctx: Context, tree: Uri): Folder? {
        val f = Folder(ctx, tree)
        fun fits(l: List<Folder.Item>) = l.any { i -> i.dir && marks.any { it.equals(i.name, true) } }
        val l = f.list()
        if (fits(l)) return f
        return l.filter { it.dir }.take(60).firstNotNullOfOrNull { i -> f.open(i).takeIf { fits(it.list()) } }
    }

    private fun config(root: Folder): Triple<Folder, Folder.Item, String>? {
        for (path in settings) {
            val dir = if ('/' in path) root.find(path.substringBeforeLast('/')) ?: continue else root
            val want = path.substringAfterLast('/')
            val items = dir.list().filter { !it.dir && if (want == "*.ini") it.name.endsWith(".ini", true) else it.name.equals(want, true) }
            for (i in items) {
                val text = dir.read(i).toString(Charsets.UTF_8)
                if (want != "*.ini" || "[$section]" in text) return Triple(dir, i, text)
            }
        }
        return null
    }

    /** Switches texture packs or recording on or off. False when the settings file was not found. */
    fun switch(root: Folder, record: Boolean, enable: Boolean, game: String? = null): Boolean {
        if (perGame != null && game != null && !record && enable) root.find(perGame)?.let { d ->
            for (i in d.list()) if (!i.dir && i.name.startsWith("${game}_", true) && i.name.endsWith(".ini", true)) {
                val text = d.read(i).toString(Charsets.UTF_8)
                if (getIni(text, section, useKey)?.let(::truthy) == false) d.write(i.name, setIni(text, section, useKey, on).toByteArray(), i)
            }
        }
        val (dir, item, text) = config(root) ?: return false
        val value = if (enable) on else when (on) { "1" -> "0"; "True" -> "False"; else -> "false" }
        val key = if (record) recordKey else useKey
        if (truthy(getIni(text, section, key).orEmpty()) == enable) return true
        val changed = setIni(text, section, key, value)
        val backup = item.name + ".before-upscaler"
        if (dir.list().none { it.name.startsWith(backup) }) dir.write(backup, text.toByteArray())
        dir.write(item.name, changed.toByteArray(), item)
        return true
    }

    fun recording(root: Folder): Boolean? = config(root)?.let { truthy(getIni(it.third, section, recordKey).orEmpty()) }

    private fun truthy(v: String) = v.lowercase() in setOf("1", "true")

    companion object {
        private val LEVELS = Regex("[-_]mip[1-9]", RegexOption.IGNORE_CASE)
        val all = listOf(
            Emulator("azahar", "Azahar", listOf("3ds"),
                "Choose the user folder you picked when you set up Azahar. It has folders named load, sdmc and nand inside.",
                listOf("sdmc", "nand", "load"), "load/textures", "load/textures/{id}", "dump/textures/{id}",
                listOf("config/config.ini"), "Utility", "custom_textures", "dump_textures", "1",
                "Custom Textures", "Dump Textures", LEVELS),
            Emulator("dolphin", "Dolphin", listOf("gc", "wii"),
                "In the file picker's side menu choose Dolphin Emulator, then use that folder.",
                listOf("Load", "GC", "Wii"), "Load/Textures", "Load/Textures/{id}", "Dump/Textures/{id}",
                listOf("Config/GFX.ini"), "Settings", "HiresTextures", "DumpTextures", "True",
                "Load Custom Textures", "Dump Textures", Regex("_mip[1-9]|^(efb|xfb)", RegexOption.IGNORE_CASE)),
            Emulator("armsx2", "ARMSX2 / NetherSX2", listOf("ps2"),
                "Choose the emulator's data folder. It has a folder named textures inside. If it is hidden under Android/data, set a custom data folder in the emulator first.",
                listOf("textures", "memcards"), "textures", "textures/{id}/replacements", "textures/{id}/dumps",
                listOf("inis/*.ini", "*.ini"), "EmuCore/GS", "LoadTextureReplacements", "DumpReplaceableTextures", "true",
                "Load Textures", "Dump Textures", LEVELS, "gamesettings"),
            Emulator("duckstation", "DuckStation", listOf("ps1"),
                "Choose DuckStation's data folder. It has folders named textures and memcards inside.",
                listOf("textures", "memcards"), "textures", "textures/{id}/replacements", "textures/{id}/dumps",
                listOf("settings.ini", "duckstation.ini", "*.ini"), "TextureReplacements", "EnableTextureReplacements", "DumpTextures", "true",
                "Enable Texture Replacements", "Dump Textures", Regex("^vram", RegexOption.IGNORE_CASE)),
            Emulator("ppsspp", "PPSSPP", listOf("psp"),
                "Choose the memory stick folder you picked in PPSSPP. It has a folder named PSP inside.",
                listOf("PSP"), "PSP/TEXTURES", "PSP/TEXTURES/{id}", "PSP/TEXTURES/{id}/new",
                listOf("PSP/SYSTEM/ppsspp.ini"), "Graphics", "ReplaceTextures", "SaveNewTextures", "True",
                "Replace textures", "Save new textures", Regex("^(?![0-9a-f]{24}(_0)?\\.png$)", RegexOption.IGNORE_CASE)),
        )

        fun of(system: String) = all.first { system in it.systems }
        /** False for consoles whose emulators have no texture packs (DS, Game Boy Advance). */
        fun has(system: String) = all.any { system in it.systems }
        fun byId(id: String) = all.first { it.id == id }

        private fun section(line: String) = line.trim().takeIf { it.startsWith("[") && it.endsWith("]") }?.drop(1)?.dropLast(1)?.trim()

        fun getIni(text: String, section: String, key: String): String? {
            var here = false
            for (l in text.lines()) {
                section(l.removePrefix("\uFEFF"))?.let { here = it == section }
                if (here && '=' in l && l.substringBefore('=').trim() == key) return l.substringAfter('=').trim()
            }
            return null
        }

        fun setIni(text: String, section: String, key: String, value: String): String {
            if (getIni(text, section, key) == value) return text
            val nl = if ("\r\n" in text) "\r\n" else "\n"
            val lines = text.split(nl).toMutableList()
            var here = false
            var start = -1
            for (n in lines.indices) {
                section(lines[n].removePrefix("\uFEFF"))?.let { here = it == section; if (here && start < 0) start = n }
                if (here && '=' in lines[n] && lines[n].substringBefore('=').trim() == key) {
                    lines[n] = "$key = $value"
                    return lines.joinToString(nl)
                }
            }
            if (start >= 0) lines.add(start + 1, "$key = $value")
            else {
                while (lines.isNotEmpty() && lines.last().isBlank()) lines.removeAt(lines.size - 1)
                lines += listOf("", "[$section]", "$key = $value", "")
            }
            return lines.joinToString(nl)
        }
    }
}

/** Which folders the user has linked. Shared by the app and the worker process, so nothing is cached. */
class Links(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("links", Context.MODE_PRIVATE)
    fun tree(e: Emulator): Uri? = prefs.getString("emu:${e.id}", null)?.let(Uri::parse)?.takeIf(::allowed)
    fun set(e: Emulator, u: Uri?) = prefs.edit().putString("emu:${e.id}", u?.toString()).apply()
    var games: Set<String>
        get() = prefs.getStringSet("games", null).orEmpty().filter { allowed(Uri.parse(it)) }.toSet()
        set(v) = prefs.edit().putStringSet("games", HashSet(v)).apply()

    private fun allowed(u: Uri) = ctx.contentResolver.persistedUriPermissions.any { it.uri == u && it.isReadPermission }
}
