package com.textureupscaler.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import kotlin.concurrent.thread

const val INK = 0xFFECEEF2.toInt()
const val DIM = 0xFF9AA1AE.toInt()
const val CARD = 0xFF20242D.toInt()
const val KEY = 0xFF2B303B.toInt()
const val BLUE = 0xFF4F8CFF.toInt()

/** A panel redraws itself from [Hub] whenever something changes while it is on a screen. */
@SuppressLint("ViewConstructor")
abstract class Panel(ctx: Context) : FrameLayout(ctx) {
    private val listener: () -> Unit = { refresh() }
    abstract fun refresh()
    override fun onAttachedToWindow() { super.onAttachedToWindow(); Hub.listen(listener) }
    override fun onDetachedFromWindow() { Hub.forget(listener); super.onDetachedFromWindow() }

    fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    fun column(pad: Int = 0) = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(pad), dp(pad), dp(pad), dp(pad)) }
    fun text(size: Float, value: String = "", colour: Int = INK) = TextView(context).apply { textSize = size; setTextColor(colour); text = value }
    fun shape(colour: Int, focused: Boolean = false) = GradientDrawable().apply {
        cornerRadius = dp(10).toFloat(); setColor(colour)
        if (focused) setStroke(dp(3), Color.WHITE)
    }
    /** Handhelds are often used with buttons, so the focused control gets a clear outline. */
    fun card(colour: Int) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), shape(colour, true))
        addState(intArrayOf(android.R.attr.state_pressed), shape(BLUE))
        addState(intArrayOf(), shape(colour))
    }
    fun button(label: String, main: Boolean = false, click: () -> Unit) = Button(context).apply {
        text = label; isAllCaps = false; stateListAnimator = null; minHeight = dp(48); minimumHeight = dp(48); minWidth = 0; minimumWidth = 0
        setPadding(dp(14), dp(6), dp(14), dp(6))
        setTextColor(if (main) 0xFF0B1020.toInt() else INK)
        background = card(if (main) BLUE else KEY)
        setOnClickListener { click() }
    }
    fun LinearLayout.add(v: View, top: Int = 8) = addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) })
    fun row(vararg v: View) = LinearLayout(context).apply {
        v.forEachIndexed { n, x -> addView(x, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (n > 0) leftMargin = dp(8) }) }
    }
    fun LinearLayout.spinner(label: String, names: List<String>, at: Int, chosen: (Int) -> Unit): Spinner {
        add(text(13f, label, DIM), 14)
        val s = Spinner(context).apply { minimumHeight = dp(48); contentDescription = label }
        s.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, names)
            .apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        s.setSelection(at)
        s.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            var last = at
            override fun onItemSelected(p: AdapterView<*>?, v: View?, n: Int, id: Long) { if (n != last) { last = n; chosen(n) } }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        add(s, 0)
        return s
    }
    fun ImageView.show(b: Bitmap?, smooth: Boolean) = setImageDrawable(b?.let { BitmapDrawable(resources, it).apply { setFilterBitmap(smooth) } })
}

/** Top screen: the game, before and after, progress. */
@SuppressLint("ViewConstructor")
class DashPanel(ctx: Context, private val swap: (() -> Unit)?) : Panel(ctx) {
    private val icon = ImageView(ctx).apply { background = shape(CARD); clipToOutline = true; scaleType = ImageView.ScaleType.FIT_CENTER; setPadding(dp(8), dp(8), dp(8), dp(8)) }
    private val name = text(18f).apply { gravity = Gravity.CENTER; maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
    private val before = ImageView(ctx)
    private val after = ImageView(ctx)
    private val beforeText = text(13f, "Before", DIM)
    private val afterText = text(13f, "After", DIM)
    private val label = text(16f, "Progress")
    private val bar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal)
    private val line1 = text(14f)
    private val line2 = text(13f, "", DIM).apply { maxLines = 6; ellipsize = TextUtils.TruncateAt.END }
    private val line3 = text(13f, "", DIM).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val cancel = button("Cancel") { Hub.cancel() }

    init {
        val all = column(14)
        val top = LinearLayout(ctx)
        fun box(v: ImageView, t: TextView) = column().apply {
            v.background = shape(CARD); v.scaleType = ImageView.ScaleType.FIT_CENTER; v.setPadding(dp(6), dp(6), dp(6), dp(6))
            addView(v, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            t.gravity = Gravity.CENTER
            add(t, 4)
        }
        val left = column().apply {
            addView(icon, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            add(name, 6)
        }
        top.addView(left, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        for ((v, t) in listOf(before to beforeText, after to afterText))
            top.addView(box(v, t), LinearLayout.LayoutParams(0, MATCH_PARENT, 1.4f).apply { leftMargin = dp(12) })
        all.addView(top, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        val head = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(cancel)
            swap?.let { s -> addView(button("Swap screens") { s() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(8) }) }
        }
        all.add(head, 6)
        all.add(bar, 4)
        all.add(line1, 4)
        all.add(line2, 2)
        all.add(line3, 2)
        addView(all, MATCH_PARENT, MATCH_PARENT)
    }

    override fun refresh() {
        val i = Hub.icon
        if (i != null) icon.show(i, false) else icon.setImageDrawable(context.getDrawable(R.drawable.icon))
        name.text = Hub.title
        before.show(Hub.before, false)
        after.show(Hub.after, true)
        beforeText.text = "Before ${Hub.beforeSize}".trim()
        bar.max = maxOf(1, Hub.total)
        bar.progress = Hub.done
        line1.text = Hub.text
        line2.text = Hub.detail
        line3.text = Hub.using
        line2.visibility = if (Hub.detail.isEmpty()) GONE else VISIBLE
        line3.visibility = if (Hub.using.isEmpty()) GONE else VISIBLE
        cancel.visibility = if (Hub.busy) VISIBLE else GONE
        keepScreenOn = Hub.busy
    }
}

/** Bottom screen: all games, one game, zip files and settings. */
@SuppressLint("ViewConstructor")
class GamesPanel(ctx: Context) : Panel(ctx) {
    private enum class Page { GRID, GAME, ZIP, SETTINGS }
    companion object { private var page = Page.GRID }        // survives moving to the other screen

    private var drawn = ""
    private var locks = listOf<View>()                        // disabled while a job runs
    private val host get() = Hub.host

    private fun go(p: Page) { page = p; drawn = ""; refresh() }
    /** Returns false when there is nothing to go back to. */
    fun back(): Boolean { if (page == Page.GRID) return false; go(Page.GRID); return true }

    override fun refresh() {
        if (page == Page.GAME && Hub.selected == null) page = Page.GRID
        // Rebuild only when the page really differs, so progress updates do not disturb scrolling.
        val now = when (page) {
            Page.GRID -> "grid ${Hub.scanning} ${Hub.unknown} ${Hub.links.games} ${Hub.games.map { it.key + it.name }.hashCode()}"
            Page.GAME -> "game ${Hub.selected!!.key} ${Hub.selected!!.system.let { s -> if (Emulator.has(s)) Hub.links.tree(Emulator.of(s)) else null }} ${Hub.busy}"
            Page.ZIP -> "zip ${host?.zip}"
            Page.SETTINGS -> "set ${Hub.devices} ${Hub.device} ${Hub.links.games} ${Emulator.all.map { Hub.links.tree(it) }} ${host?.screens}"
        }
        if (now != drawn) {
            val y = (getChildAt(0) as? ScrollView)?.scrollY.takeIf { drawn.take(3) == now.take(3) }
            drawn = now
            removeAllViews()
            locks = emptyList()
            when (page) { Page.GRID -> grid(); Page.GAME -> game(Hub.selected!!); Page.ZIP -> zip(); Page.SETTINGS -> settings() }
            if (y != null) (getChildAt(0) as? ScrollView)?.let { s -> s.post { s.scrollTo(0, y) } }
        }
        locks.forEach { it.isEnabled = !Hub.busy; it.alpha = if (Hub.busy) .5f else 1f }
    }

    private fun page(title: String): LinearLayout {
        val col = column(16)
        col.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(button("Back") { back() })
            addView(text(20f, title).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(12) })
        })
        addView(ScrollView(context).apply { addView(col) }, MATCH_PARENT, MATCH_PARENT)
        return col
    }

    // ---------------------------------------------------------------- all games
    private fun grid() {
        val col = column(12)
        col.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(text(20f, "All Games"), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(button("Zip file") { go(Page.ZIP) })
            addView(button("Settings") { go(Page.SETTINGS) }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(8) })
        })
        if (Hub.games.isEmpty()) {
            val none = Hub.links.games.isEmpty()
            col.add(text(15f, when {
                Hub.scanning -> "Looking for games..."
                none -> "Choose the folder that holds your games. They will show up here."
                else -> "No games were recognised in that folder."
            }, DIM), 20)
            if (!Hub.scanning) col.add(button(if (none) "Choose games folder" else "Add another folder", true) { host?.pickGames() }, 12)
        } else {
            if (Hub.scanning) col.add(text(13f, "Looking for games...", DIM), 4)
            else if (Hub.unknown > 0) col.add(text(13f, "Files not recognised as games: ${Hub.unknown}", DIM), 4)
            val g = GridView(context).apply {
                numColumns = 3; horizontalSpacing = dp(10); verticalSpacing = dp(10); selector = card(Color.TRANSPARENT)
                isDrawSelectorOnTop = true; clipToPadding = false; setPadding(0, dp(4), 0, dp(12))
                adapter = Games()
                setOnItemClickListener { _, _, n, _ -> Hub.selected = Hub.games.getOrNull(n); go(Page.GAME); Hub.changed() }
            }
            col.addView(g, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) })
        }
        addView(col, MATCH_PARENT, MATCH_PARENT)
    }

    private inner class Games : BaseAdapter() {
        private val list = Hub.games
        override fun getCount() = list.size
        override fun getItem(n: Int) = list[n]
        override fun getItemId(n: Int) = n.toLong()
        override fun getView(n: Int, old: View?, parent: ViewGroup): View {
            val v = old as? LinearLayout ?: column(8).apply {
                background = shape(CARD)
                gravity = Gravity.CENTER_HORIZONTAL
                addView(FrameLayout(context).apply {
                    addView(ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }, MATCH_PARENT, MATCH_PARENT)
                    addView(text(26f, "", BLUE).apply { gravity = Gravity.CENTER }, MATCH_PARENT, MATCH_PARENT)
                }, LinearLayout.LayoutParams(MATCH_PARENT, dp(72)))
                addView(text(13f).apply { gravity = Gravity.CENTER; setLines(2); ellipsize = TextUtils.TruncateAt.END }, MATCH_PARENT, WRAP_CONTENT)
                addView(text(11f, "", DIM).apply { gravity = Gravity.CENTER; maxLines = 1 }, MATCH_PARENT, WRAP_CONTENT)
            }
            val g = list[n]
            val art = v.getChildAt(0) as FrameLayout
            val pic = g.icon?.let { Hub.picture(it.path) }
            (art.getChildAt(0) as ImageView).show(pic, g.system != "3ds")
            (art.getChildAt(1) as TextView).text = if (pic == null) g.name.split(' ', '-').filter { it.isNotEmpty() }.take(3).joinToString("") { it.take(1).uppercase() } else ""
            (v.getChildAt(1) as TextView).text = g.name
            val packs = Emulator.has(g.system)
            (v.getChildAt(2) as TextView).text = Hub.presets.console(g.system).name + if (packs) "" else ", no packs"
            v.alpha = if (packs) 1f else .55f
            return v
        }
    }

    // ---------------------------------------------------------------- one game
    private fun game(g: Game) {
        val col = page(g.name)
        val c = Hub.presets.console(g.system)
        if (!Emulator.has(g.system)) {
            col.add(text(13f, c.name, DIM), 4)
            col.add(text(15f, "Texture packs cannot be installed for ${c.name} games: none of the emulators this app works with loads them for this console."), 14)
            return
        }
        val e = Emulator.of(g.system)
        val tree = Hub.links.tree(e)
        col.add(text(13f, "${c.name}, ${g.id}", DIM), 4)
        val rom = g.system == "3ds" && g.file != null
        if (tree == null) {
            col.add(text(15f, "Link ${e.label} so the finished textures can go straight into the right folder."), 14)
            col.add(text(13f, e.hint, DIM), 4)
            col.add(button("Link ${e.label}", true) { host?.pickEmulator(e) }, 10)
            if (rom) col.add(zipButton(g))
            return
        }
        val info = text(14f, if (rom) "Textures are taken straight from the game file." else "Checking...", DIM)
        val area = column()
        col.add(info, 12)
        col.add(area, 0)
        val was = drawn
        thread {
            val r = runCatching {
                val root = e.root(context, tree) ?: error("${e.label}'s folder could not be opened. Link it again.")
                Triple(EmulatorSink.occupied(root, e, g.id), if (rom) 0 else dumps(root, e, g.id), if (rom) null else e.recording(root))
            }
            post {
                if (drawn != was) return@post
                r.onFailure {
                    info.text = it.message ?: "${e.label}'s folder could not be opened."
                    area.add(button("Link ${e.label} again", true) { host?.pickEmulator(e) }, 10)
                }.onSuccess { (occupied, dumped, recording) -> actions(area, info, g, e, tree, rom, occupied, dumped, recording) }
                refresh()
            }
        }
    }

    private fun dumps(root: Folder, e: Emulator, id: String): Int {
        fun n(f: Folder): Int = f.list().sumOf { if (it.dir) n(f.open(it)) else if (e.usable(it.name)) 1 else 0 }
        return root.find(e.dumpPath(id))?.let(::n) ?: 0
    }

    private fun zipButton(g: Game) = button("Save as a zip instead") { host?.saveGame(g) }.also { locks = locks + it }

    private fun actions(area: LinearLayout, info: TextView, g: Game, e: Emulator, tree: Uri, rom: Boolean, occupied: Boolean, dumped: Int, recording: Boolean?) {
        val c = Hub.presets.console(g.system)
        if (!rom) {
            info.text = if (dumped > 0) "$dumped textures recorded by ${e.label}."
                else "${c.name} textures only get their names while the game runs, so ${e.label} has to record them. Turn recording on, play for a while, then come back."
            if (recording == null) area.add(text(13f, "Turn on \"${e.recordName}\" in ${e.label}'s graphics settings to record.", DIM), 6)
            else area.add(button(if (recording) "Stop recording in ${e.label}" else "Turn on recording in ${e.label}", dumped == 0 && !recording) {
                thread {
                    val ok = runCatching { e.switch(e.root(context, tree)!!, record = true, enable = !recording) }.getOrDefault(false)
                    post {
                        Hub.text = if (!ok) "${e.label}'s settings could not be changed." else if (recording) "Recording is off." else "Recording is on. Restart ${e.label}, then play ${g.name}."
                        drawn = ""
                        Hub.changed()
                    }
                }
            }, 10)
            if (dumped == 0) return
        }
        val size = text(13f, "", DIM)
        fun say() { size.text = "Each texture becomes ${Hub.factor(c)}x wider and taller." }
        val s = area.spinner("Texture style", Hub.presets.styles.map { it.name }, Hub.presets.styles.indexOf(Hub.styleOf(c))) { Hub.setStyle(c, Hub.presets.styles[it]) }
        say()
        area.add(size, 2)
        if (occupied) area.add(text(14f, "This game already has a texture pack. It will be kept as a backup folder next to the new one.", 0xFFFFC46B.toInt()), 12)
        val go = button(if (occupied) "Back up the old pack and install" else "Upscale and install", true) { Hub.upscaleGame(g, occupied) }
        area.add(go, 12)
        locks = locks + listOf(s, go)
        area.add(zipButton(g))
    }

    // ---------------------------------------------------------------- zip files
    private fun zip() {
        val col = page("Upscale a zip")
        val zip = host?.zip
        val pick = button(zip?.second ?: "Choose a zip of textures", zip == null) { host?.pickZip() }
        col.add(pick, 14)
        val all = Hub.presets.consoles
        val at = Hub.prefs.getInt("console", 0).coerceIn(all.indices)
        val con = col.spinner("Original console", all.map { it.name }, at) { Hub.prefs.edit().putInt("console", it).apply(); go(Page.ZIP) }
        val c = all[at]
        val style = col.spinner("Texture style", Hub.presets.styles.map { it.name }, Hub.presets.styles.indexOf(Hub.styleOf(c))) { Hub.setStyle(c, Hub.presets.styles[it]) }
        val n = Hub.factor(c)
        col.add(text(13f, "Each texture becomes ${n}x wider and taller. 64x64 becomes ${64 * n}x${64 * n}. Change the amount in Settings.", DIM), 2)
        val go = button("Upscale", zip != null) { host?.saveZip(c) }
        col.add(go, 16)
        locks = listOf(pick, con, style, go)
    }

    // ---------------------------------------------------------------- settings
    private fun settings() {
        val col = page("Settings")
        val p = Hub.presets
        fun head(t: String) = col.add(text(16f, t), 24)

        head("Emulators")
        for (e in Emulator.all) {
            val linked = Hub.links.tree(e) != null
            val names = e.systems.joinToString(" and ") { p.console(it).name }
            col.add(button("${e.label} for $names: ${if (linked) "linked" else "not linked"}") { host?.pickEmulator(e) })
        }
        head("Games")
        for (g in Hub.links.games) {
            val name = Uri.parse(g).lastPathSegment?.substringAfterLast(':').orEmpty().ifEmpty { "Storage" }
            col.add(button("Forget folder: $name") { Hub.links.games -= g; Hub.rescan() })
        }
        col.add(row(button("Add games folder") { host?.pickGames() }, button("Look again") { Hub.rescan() }))

        head("Quality")
        val target = col.spinner("Games are shown at", p.targets.map { it.name }, Hub.targetIndex) { Hub.prefs.edit().putInt("target", it).apply() }
        val amount = col.spinner("Upscale amount", Hub.scales.map { if (it == 0) "Auto" else "${it}x" }, Hub.scaleIndex) { Hub.prefs.edit().putInt("scale", it).apply() }

        head("Processor")
        val dev = col.spinner("Run on", Hub.devices.map { it.second }, Hub.devices.indexOfFirst { it.first == Hub.device }.coerceAtLeast(0)) {
            Hub.device = Hub.devices[it].first; Hub.changed()
        }
        val fastest = button("Test all and use the fastest") { Hub.startTests() }
        col.add(fastest)
        locks = listOf(target, amount, dev, fastest)
        if (Drivers.supported) {
            val add = button("Add Adreno driver") { host?.pickDriver() }
            val r = if (Hub.device.startsWith("driver:")) row(add, button("Remove driver") { host?.removeDriver() }) else row(add)
            col.add(r)
        } else col.add(text(13f, "Custom Adreno (Turnip) drivers need a Snapdragon device.", DIM), 6)

        val s = host?.screens ?: return
        if (s != Screens.ONE) {
            head("Screens")
            col.add(button(if (s == Screens.TWO) "Use one screen only" else "Use both screens") { host?.toggleSecond() })
            if (s == Screens.TWO) col.add(button("Swap screens") { host?.swap() })
        }
    }
}

enum class Screens { ONE, TWO, TURNED_OFF }
