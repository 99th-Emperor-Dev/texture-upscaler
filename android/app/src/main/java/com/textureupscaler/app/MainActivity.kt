package com.textureupscaler.app

import android.Manifest
import android.app.Activity
import android.app.ActivityOptions
import android.app.AlertDialog
import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Display
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import kotlin.concurrent.thread

private fun View.keepClearOfBars() = setOnApplyWindowInsetsListener { v, i ->
    if (Build.VERSION.SDK_INT >= 30) {
        val b = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        v.setPadding(b.left, b.top, b.right, b.bottom)
    } else @Suppress("DEPRECATION")
        v.setPadding(i.systemWindowInsetLeft, i.systemWindowInsetTop, i.systemWindowInsetRight, i.systemWindowInsetBottom)
    i
}

/** Holds one panel on two-screen devices, or both on ordinary phones. Also opens all file pickers. */
class MainActivity : Activity() {
    private val prefs get() = Hub.prefs
    private val displays by lazy { getSystemService(DisplayManager::class.java) }
    private var second: Presentation? = null
    private var games: GamesPanel? = null
    private var layout = ""                        // what is on screen now
    var screens = Screens.ONE
        private set
    /** The chosen zip and its name. */
    var zip: Pair<Uri, String>? = null
        private set
    private var emulator: Emulator? = null         // being linked
    private var console: Console? = null
    private var saving: Game? = null
    private var picking = false
    private var stopped = false

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        Hub.start(this)
        Hub.host = this
        saved?.getString("emulator")?.let { emulator = Emulator.byId(it) }
        saved?.getString("saving")?.let { k -> saving = Hub.games.find { it.key == k } }
        saved?.getString("console")?.let { console = Hub.presets.console(it) }
        saved?.getString("zip")?.let { zip = Uri.parse(it) to nameOf(Uri.parse(it)) }
        val notify = Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT >= 33 && saved == null && checkSelfPermission(notify) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(notify), 9)
        displays.registerDisplayListener(watcher, null)
    }

    override fun onSaveInstanceState(b: Bundle) {
        super.onSaveInstanceState(b)
        b.putString("emulator", emulator?.id); b.putString("saving", saving?.key); b.putString("console", console?.id)
        b.putString("zip", zip?.first?.toString())
    }

    override fun onStart() { super.onStart(); stopped = false; picking = false; arrange() }

    private fun leaveSecond() { closeSecond(); layout = "" }

    override fun onStop() {
        super.onStop()
        stopped = true
        // While a file picker is open the second screen stays, because it says which folder to choose.
        if (!isChangingConfigurations && !picking) leaveSecond()
    }

    override fun onDestroy() {
        displays.unregisterDisplayListener(watcher)
        closeSecond()
        if (Hub.host === this) Hub.host = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(c: android.content.res.Configuration) { super.onConfigurationChanged(c); arrange() }

    // ---------------------------------------------------------------- screens
    private val watcher = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = later()
        override fun onDisplayRemoved(id: Int) = later()
        override fun onDisplayChanged(id: Int) {}
        private fun later() { window.decorView.post { if (!isDestroyed && window.decorView.isShown) arrange() } }
    }

    @Suppress("DEPRECATION")
    private fun here(): Display = windowManager.defaultDisplay

    /** Looked up every time: the numbers differ between devices. */
    private fun other(): Display? = displays.displays.filter {
        it.displayId != here().displayId && it.flags and Display.FLAG_PRIVATE == 0 && it.state != Display.STATE_OFF
    }.maxByOrNull { it.mode.physicalWidth * it.mode.physicalHeight }

    fun swap() { prefs.edit().putBoolean("swap", !prefs.getBoolean("swap", false)).apply(); arrange() }
    fun toggleSecond() { prefs.edit().putBoolean("single", !prefs.getBoolean("single", false)).apply(); arrange(); Hub.changed() }

    private fun arrange() {
        val o = other()
        screens = if (o == null) Screens.ONE else if (prefs.getBoolean("single", false)) Screens.TURNED_OFF else Screens.TWO
        val two = screens == Screens.TWO
        val wide = resources.configuration.run { screenWidthDp > screenHeightDp }
        // The main screen is the upper one on these handhelds, so it gets the pictures and progress.
        val dashHere = (here().displayId == Display.DEFAULT_DISPLAY) != prefs.getBoolean("swap", false)
        val want = if (two) "two ${o!!.displayId} $dashHere" else "one $wide"
        if (want == layout) return
        closeSecond()
        layout = want
        games = null
        if (two) {
            setContentView(panel(this, dashHere).apply { keepClearOfBars() })
            openSecond(o!!, !dashHere)
        } else {
            val g = GamesPanel(this)
            games = g
            setContentView(LinearLayout(this).apply {
                orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                keepClearOfBars()
                if (wide) { addView(DashPanel(context, null), LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)); addView(g, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)) }
                else { addView(DashPanel(context, null), LinearLayout.LayoutParams(MATCH_PARENT, 0, 2f)); addView(g, LinearLayout.LayoutParams(MATCH_PARENT, 0, 3f)) }
            })
        }
    }

    private fun panel(ctx: Context, dash: Boolean): View =
        if (dash) DashPanel(ctx) { swap() } else GamesPanel(ctx).also { games = it }

    private fun openSecond(d: Display, dash: Boolean) {
        try {
            second = object : Presentation(this, d, R.style.App) {
                override fun onCreate(b: Bundle?) {
                    super.onCreate(b)
                    setContentView(panel(context, dash).apply { keepClearOfBars() })
                }
                @Deprecated("Deprecated in Java")
                override fun onBackPressed() { back() }
            }.apply { setCancelable(false); setOnKeyListener { _, k, e -> k == KeyEvent.KEYCODE_BACK && e.action == KeyEvent.ACTION_UP && run { back(); true } }; show() }
        } catch (e: WindowManager.InvalidDisplayException) {
            second = null
            SecondActivity.dash = dash
            // Some handhelds do not mark their second panel for presentations. A normal screen works there.
            runCatching {
                startActivity(Intent(this, SecondActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    ActivityOptions.makeBasic().setLaunchDisplayId(d.displayId).toBundle())
            }.onFailure { prefs.edit().putBoolean("single", true).apply(); arrange() }
        }
    }

    private fun closeSecond() {
        second?.let { runCatching { it.dismiss() } }
        second = null
        SecondActivity.now?.finish()
    }

    fun back() {
        if (stopped) return leaveSecond()                 // the user left through the picker
        if (games?.back() != true && SecondActivity.now?.games?.back() != true) moveTaskToBack(true)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = back()

    // ---------------------------------------------------------------- files
    private fun openFile(code: Int) = ask(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
        .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")), code)

    private fun ask(i: Intent, code: Int) {
        @Suppress("DEPRECATION")
        runCatching { startActivityForResult(i, code); picking = true }.onFailure { say("This device has no file picker.") }
    }

    private fun say(s: String) { Hub.text = s; Hub.detail = ""; Hub.using = ""; Hub.changed() }

    fun pickZip() = openFile(1)
    fun pickDriver() = openFile(3)
    fun pickGames() = ask(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 4)
    fun pickEmulator(e: Emulator) { emulator = e; say(e.hint); ask(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 5) }

    private fun createZip(name: String, code: Int) = ask(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
        .setType("application/zip").putExtra(Intent.EXTRA_TITLE, name), code)

    fun saveZip(c: Console) {
        val z = zip ?: return pickZip()
        console = c
        createZip(z.second.removeSuffix(".zip").removeSuffix(".ZIP") + "_${Hub.factor(c)}x.zip", 2)
    }

    fun saveGame(g: Game) {
        saving = g
        createZip(g.name.replace(Regex("[^\\p{L}\\p{N} ._-]"), "") + " ${Hub.factor(Hub.presets.console(g.system))}x.zip", 6)
    }

    private fun nameOf(u: Uri) = runCatching {
        contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: "textures.zip"

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (result != RESULT_OK) return
        val both = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        when (code) {
            1 -> { zip = uri to nameOf(uri); say("Ready") }
            2 -> Hub.upscaleZip(zip?.first ?: return, zip!!.second, uri, console ?: return)
            3 -> installDriver(uri)
            4 -> {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                Hub.links.games += uri.toString()
                Hub.rescan()
            }
            5 -> {
                val e = emulator ?: return
                contentResolver.takePersistableUriPermission(uri, both)
                say("Checking the folder...")
                thread {
                    val ok = runCatching { e.root(this, uri) != null }.getOrDefault(false)
                    runOnUiThread {
                        if (ok) { Hub.links.set(e, uri); say("${e.label} is linked."); Hub.rescan() }
                        else say("That does not look like ${e.label}'s folder. ${e.hint}")
                    }
                }
            }
            6 -> Hub.upscaleGame(saving ?: return, false, uri)
        }
    }

    private fun installDriver(uri: Uri) {
        say("Installing the driver...")
        thread {
            val r = runCatching { Drivers.install(this, uri) }
            runOnUiThread {
                r.onSuccess { d ->
                    Hub.device = "driver:${d.id}"
                    Hub.listDevices()
                    say("${d.label} was added. Use the test button to see if it is faster on this device.")
                }.onFailure { say(it.message ?: "The driver could not be installed") }
            }
        }
    }

    fun removeDriver() {
        val (id, label) = Hub.devices.first { it.first == Hub.device }
        AlertDialog.Builder(this).setTitle("Remove this driver?").setMessage(label.removePrefix("GPU with "))
            .setNegativeButton("Keep", null).setPositiveButton("Remove") { _, _ ->
                Drivers.remove(this, id.removePrefix("driver:"))
                Hub.device = "auto"
                Hub.listDevices()
                Hub.changed()
            }.show()
    }

    fun problems(list: List<String>, more: Int) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this).setTitle("Some files need a look")
            .setMessage(list.joinToString("\n\n") + if (more > 0) "\n\n...and $more more" else "")
            .setPositiveButton("OK", null).show()
    }
}

/** The second panel as a normal screen, for displays that refuse presentation windows. */
class SecondActivity : Activity() {
    companion object {
        var dash = false
        var now: SecondActivity? = null
    }

    var games: GamesPanel? = null
        private set

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (Hub.host == null) return finish()
        now = this
        val v: View = if (dash) DashPanel(this) { Hub.host?.swap() } else GamesPanel(this).also { games = it }
        setContentView(v.apply { keepClearOfBars() })
    }

    override fun onDestroy() { if (now === this) now = null; super.onDestroy() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { Hub.host?.back() }
}
