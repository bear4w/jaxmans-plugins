package app.jaxman.voicechanger

import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.media.AudioManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.abs

/** Floating soundpad button shown over other apps during a call. */
object Overlay {
    private const val PREFS = "jaxman.voicechanger.overlay"
    private val main = Handler(Looper.getMainLooper())
    private var view: View? = null
    private var tick: Runnable? = null
    private var x = 0
    private var y = 300
    private var expanded = false
    @Volatile private var error = ""
    private var guard: Runnable? = null

    /** Checks every second and puts the button back if Android or Discord dropped it. */
    private fun keepAlive(app: Context) {
        if (guard != null) return
        var missed = 0
        val r = object : Runnable {
            override fun run() {
                if (wanted(app)) {
                    // Two misses in a row, so a window that is still attaching is left alone.
                    missed = if (view?.isAttachedToWindow == true) 0 else missed + 1
                    if (missed >= 2) {
                        missed = 0
                        if (expanded) panel(app) else bubble(app)
                    }
                } else if (view != null) {
                    remove(app)
                    expanded = false
                }
                main.postDelayed(this, 1000)
            }
        }
        guard = r
        main.postDelayed(r, 1000)
    }

    /** Why the button isn't showing, or "" when there's nothing wrong. */
    fun problem(ctx: Context): String = when {
        !isOn(ctx) -> ""
        !Settings.canDrawOverlays(ctx) -> "Not allowed yet: turn on \"display over other apps\" for Discord"
        error.isNotEmpty() -> error
        !inCall(ctx) -> "No call detected (audio mode ${audio(ctx).mode}, mic off)"
        else -> ""
    }

    /** Removes it after any pending sync, for when the plugin is turned off. */
    fun shutdown(ctx: Context) {
        val app = ctx.applicationContext
        main.post {
            guard?.let { main.removeCallbacks(it) }
            guard = null
            rebuild?.let { main.removeCallbacks(it) }
            rebuild = null
            callbacks?.let { app.unregisterComponentCallbacks(it) }
            callbacks = null
            expanded = false
            remove(app)
        }
    }

    private var callbacks: ComponentCallbacks? = null
    private var rebuild: Runnable? = null

    /** After a rotation, puts the small button back using the new screen size. */
    private fun watch(app: Context) {
        if (callbacks != null) return
        val r = Runnable {
            remove(app)
            expanded = false
            if (wanted(app)) bubble(app)
        }
        val c = object : ComponentCallbacks {
            override fun onConfigurationChanged(c: Configuration) {
                main.removeCallbacks(r)
                main.postDelayed(r, 700)
            }
            override fun onLowMemory() {}
        }
        rebuild = r
        callbacks = c
        app.registerComponentCallbacks(c)
    }

    /** The real size of the screen right now. The app context's metrics can be out of date. */
    @Suppress("DEPRECATION")
    private fun screenSize(ctx: Context): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= 30) {
            val r = wm(ctx).maximumWindowMetrics.bounds
            r.width() to r.height()
        } else {
            val m = DisplayMetrics().also { wm(ctx).defaultDisplay.getRealMetrics(it) }
            m.widthPixels to m.heightPixels
        }

    private fun audio(ctx: Context) = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** Something is recording the mic right now, which Discord does during a call. */
    private fun recording(ctx: Context) =
        runCatching { audio(ctx).activeRecordingConfigurations.isNotEmpty() }.getOrDefault(false)

    /** Some phones never switch to a call audio mode, so a live mic counts as a call too. */
    private fun inCall(ctx: Context): Boolean {
        val mode = audio(ctx).mode
        return mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_IN_CALL || recording(ctx)
    }

    private fun wanted(ctx: Context) = isOn(ctx) && inCall(ctx) && Settings.canDrawOverlays(ctx)

    fun isOn(ctx: Context) = ctx.getSharedPreferences(PREFS, 0).getBoolean("on", false)

    /** Returns "" on success, or what the user needs to do. */
    fun set(ctx: Context, on: Boolean): String {
        ctx.getSharedPreferences(PREFS, 0).edit().putBoolean("on", on).apply()
        sync(ctx)
        if (!on || Settings.canDrawOverlays(ctx)) return ""
        return runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + ctx.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            "Allow \"display over other apps\", then turn this on again"
        }.getOrElse { "Allow \"display over other apps\" for Discord in Android settings" }
    }

    fun sync(ctx: Context) {
        val app = ctx.applicationContext
        main.post {
            watch(app)
            keepAlive(app)
            if (wanted(app)) {
                if (view == null) bubble(app)
            } else remove(app)
        }
    }

    fun remove(ctx: Context) {
        tick?.let { main.removeCallbacks(it) }
        tick = null
        view?.let { v -> runCatching { wm(ctx).removeViewImmediate(v) } }
        view = null
    }

    private fun wm(ctx: Context) = ctx.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private fun params(width: Int) = WindowManager.LayoutParams(
        width, WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT,
    ).also { it.gravity = Gravity.TOP or Gravity.START; it.x = x; it.y = y }

    private fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    private fun round(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = radius.toFloat() }

    private fun bubble(ctx: Context) {
        remove(ctx)
        expanded = false
        // Keep it on screen after a rotation.
        val (sw, sh) = screenSize(ctx)
        x = x.coerceIn(0, maxOf(0, sw - dp(ctx, 52)))
        y = y.coerceIn(0, maxOf(0, sh - dp(ctx, 100)))
        val b = TextView(ctx).apply {
            text = "\u266B"
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = round(ACCENT, dp(ctx, 26))
            elevation = dp(ctx, 8).toFloat()
        }
        val p = params(dp(ctx, 52)).also { it.height = dp(ctx, 52) }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        b.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = p.x; startY = p.y }
                MotionEvent.ACTION_MOVE -> {
                    p.x = startX + (e.rawX - downX).toInt()
                    p.y = startY + (e.rawY - downY).toInt()
                    x = p.x; y = p.y
                    runCatching { wm(ctx).updateViewLayout(b, p) }
                }
                MotionEvent.ACTION_UP ->
                    if (abs(e.rawX - downX) < dp(ctx, 8) && abs(e.rawY - downY) < dp(ctx, 8)) panel(ctx)
            }
            true
        }
        runCatching { wm(ctx).addView(b, p) }
            .onSuccess { view = b; error = "" }
            .onFailure { error = "Android blocked it: ${it.message}" }
    }

    private val ACCENT = Color.rgb(88, 101, 242)
    private val CARD = Color.argb(248, 17, 18, 20)
    private val SURFACE = Color.rgb(30, 31, 34)
    private val TILE = Color.rgb(43, 45, 49)
    private val MUTED = Color.rgb(163, 166, 175)

    private fun label(ctx: Context, value: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(ctx).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun chip(ctx: Context, value: String, color: Int, radius: Int, onTap: () -> Unit) = label(ctx, value, 14f, bold = true).apply {
        gravity = Gravity.CENTER
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        background = round(color, dp(ctx, radius))
        setOnClickListener { onTap() }
    }

    private fun slider(ctx: Context, limit: Int, start: Int, onChange: (Int) -> Unit, onDone: (Int) -> Unit) = SeekBar(ctx).apply {
        max = limit
        progress = start
        progressTintList = ColorStateList.valueOf(ACCENT)
        thumbTintList = ColorStateList.valueOf(Color.WHITE)
        progressBackgroundTintList = ColorStateList.valueOf(MUTED)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, v: Int, fromUser: Boolean) { if (fromUser) onChange(v) }
            override fun onStartTrackingTouch(s: SeekBar) { s.isPressed = true }
            override fun onStopTrackingTouch(s: SeekBar) { s.isPressed = false; onDone(s.progress) }
        })
    }

    /** Opens the soundpad. If that fails, the button comes back and the reason is shown. */
    private fun panel(ctx: Context) {
        runCatching { openPanel(ctx) }.onFailure {
            bubble(ctx)
            error = "Couldn't open the soundpad: ${it.message}"
        }
    }

    private fun openPanel(ctx: Context) {
        remove(ctx)
        expanded = true
        val (screenWidth, screenHeight) = screenSize(ctx)
        val wide = screenWidth > screenHeight
        val width = minOf(dp(ctx, if (wide) 560 else 320), screenWidth - dp(ctx, 16))
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 14))
            background = round(CARD, dp(ctx, 24))
        }

        val header = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(label(ctx, "Soundpad", 18f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(chip(ctx, "\u2715", TILE, 16) { bubble(ctx) }, LinearLayout.LayoutParams(dp(ctx, 32), dp(ctx, 32)))
        box.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(ctx, 10) })

        // Two tiles per row.
        val grid = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val pads = Soundpad.list(ctx)
        val tiles = (0 until pads.length()).map { i ->
            chip(ctx, pads.getJSONObject(i).getString("name"), TILE, 14) { Soundpad.play(ctx, i) }.apply {
                textSize = 13f
                setPadding(dp(ctx, 8), 0, dp(ctx, 8), 0)
            }
        }
        tiles.chunked(2).forEach { pair ->
            val row = LinearLayout(ctx)
            pair.forEach { row.addView(it, LinearLayout.LayoutParams(0, dp(ctx, 52), 1f).apply { setMargins(dp(ctx, 3), dp(ctx, 3), dp(ctx, 3), dp(ctx, 3)) }) }
            if (pair.size == 1) row.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f).apply { setMargins(dp(ctx, 3), 0, dp(ctx, 3), 0) })
            grid.addView(row)
        }
        if (tiles.isEmpty()) grid.addView(label(ctx, "Add sounds in Discord first", 14f, MUTED))
        val rows = maxOf((tiles.size + 1) / 2, 1)
        val room = screenHeight - dp(ctx, if (wide) 100 else 340)
        val gridHeight = minOf(dp(ctx, 58) * rows, dp(ctx, 232), maxOf(room, dp(ctx, 58)))

        val player = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 8), dp(ctx, 10), dp(ctx, 8), dp(ctx, 10))
            background = round(SURFACE, dp(ctx, 18))
        }
        val name = label(ctx, "", 14f, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        player.addView(name, LinearLayout.LayoutParams(-1, -2))
        val bar = slider(ctx, 1, 0, {}) { Soundpad.seek(ctx, it.toLong()) }
        player.addView(bar, LinearLayout.LayoutParams(-1, dp(ctx, 30)))
        val times = LinearLayout(ctx).apply { setPadding(dp(ctx, 8), 0, dp(ctx, 8), 0) }
        val now = label(ctx, "0:00", 11f, MUTED)
        val total = label(ctx, "0:00", 11f, MUTED).apply { gravity = Gravity.END }
        times.addView(now, LinearLayout.LayoutParams(0, -2, 1f))
        times.addView(total, LinearLayout.LayoutParams(0, -2, 1f))
        player.addView(times)

        val controls = LinearLayout(ctx).apply { gravity = Gravity.CENTER }
        fun control(value: String, color: Int, size: Int, onTap: () -> Unit) = chip(ctx, value, color, size / 2, onTap).also {
            controls.addView(it, LinearLayout.LayoutParams(dp(ctx, size), dp(ctx, size)).apply { marginStart = dp(ctx, 4); marginEnd = dp(ctx, 4) })
        }
        fun jump(by: Long) = Soundpad.seek(ctx, Soundpad.last(ctx).getLong("positionMs") + by)
        control("\u221210", TILE, 40) { jump(-10000) }
        val play = control("\u25B6\uFE0E", ACCENT, 52) {
            if (MusicPlayer.state == MusicPlayer.State.Idle) Soundpad.resume(ctx) else MusicPlayer.togglePause()
        }
        control("+10", TILE, 40) { jump(10000) }
        control("\u25A0", TILE, 40) { MusicPlayer.stop() }
        val loop = control("\u27F3", if (MusicPlayer.loop) ACCENT else TILE, 40) {}
        loop.setOnClickListener {
            Soundpad.setLoop(ctx, !MusicPlayer.loop)
            loop.background = round(if (MusicPlayer.loop) ACCENT else TILE, dp(ctx, 20))
        }
        player.addView(controls, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(ctx, 6) })

        val start = (MusicPlayer.volume * 100).toInt()
        val percent = label(ctx, "Volume $start%", 11f, MUTED).apply { setPadding(dp(ctx, 8), dp(ctx, 8), 0, 0) }
        player.addView(percent)
        player.addView(slider(ctx, 200, start, { Soundpad.setVolume(ctx, it / 100f); percent.text = "Volume $it%" }) {}, LinearLayout.LayoutParams(-1, dp(ctx, 28)))

        val scroll = ScrollView(ctx).apply { addView(grid) }
        if (wide) {
            val body = LinearLayout(ctx)
            body.addView(scroll, LinearLayout.LayoutParams(0, gridHeight, 1f).apply { marginEnd = dp(ctx, 10) })
            body.addView(player, LinearLayout.LayoutParams(dp(ctx, 270), -2))
            box.addView(body)
        } else {
            box.addView(scroll, LinearLayout.LayoutParams(-1, gridHeight).apply { bottomMargin = dp(ctx, 8) })
            box.addView(player, LinearLayout.LayoutParams(-1, -2))
        }

        fun fmt(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)
        var lit = -2
        val update = object : Runnable {
            override fun run() {
                val l = Soundpad.last(ctx)
                val dur = l.getLong("durationMs")
                val pos = l.getLong("positionMs")
                val index = l.getInt("index")
                if (index != lit) {
                    lit = index
                    tiles.forEachIndexed { i, tile -> tile.background = round(if (i == index) ACCENT else TILE, dp(ctx, 14)) }
                }
                bar.max = dur.toInt()
                if (!bar.isPressed) bar.progress = pos.toInt()
                name.text = l.getString("name").ifEmpty { "Pick a sound" }
                now.text = fmt(pos)
                total.text = fmt(dur)
                play.text = if (MusicPlayer.state == MusicPlayer.State.Playing) "\u275A\u275A" else "\u25B6\uFE0E"
                main.postDelayed(this, 300)
            }
        }

        val p = params(width).also { it.x = x.coerceIn(0, maxOf(0, screenWidth - width)); it.y = if (wide) dp(ctx, 8) else minOf(y, dp(ctx, 80)) }
        wm(ctx).addView(box, p)
        view = box
        error = ""
        tick = update
        update.run()
    }
}
