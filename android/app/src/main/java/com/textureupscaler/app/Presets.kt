package com.textureupscaler.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class Console(val id: String, val name: String, val height: Int, val style: String)
class Target(val name: String, val height: Int)
class Style(val id: String, val name: String, val scales: IntArray, val models: Array<String>)

/** The same presets.json the PC app uses. */
class Presets(ctx: Context) {
    private val json = JSONObject(ctx.assets.open("presets.json").bufferedReader().readText())
    val consoles = json.getJSONArray("consoles").map { Console(it.getString("id"), it.getString("name"), it.getInt("height"), it.getString("style")) }
    val targets = json.getJSONArray("targets").map { Target(it.getString("name"), it.getInt("height")) }
    val defaultTarget = targets.indexOfFirst { it.name == json.getString("default_target") }
    val styles = json.getJSONArray("styles").map { s ->
        val m = s.getJSONObject("models")
        val keys = m.keys().asSequence().map { it.toInt() }.sorted().toList()
        Style(s.getString("id"), s.getString("name"), keys.toIntArray(), keys.map { m.getString("$it") }.toTypedArray())
    }

    fun console(id: String) = consoles.first { it.id == id }
    fun style(id: String) = styles.first { it.id == id }

    private fun <T> JSONArray.map(f: (JSONObject) -> T) = (0 until length()).map { f(getJSONObject(it)) }

    companion object {
        /** Smallest whole multiple that reaches the target, or about 0.6 of it for smaller files. */
        fun autoScale(console: Int, target: Int, small: Boolean): Int {
            val n = maxOf(1, (target + console - 1) / console)
            return if (small) maxOf(minOf(n, 2), (n * 6 + 5) / 10) else n
        }
    }
}
