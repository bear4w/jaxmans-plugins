package app.jaxman.voicechanger

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.media.AudioManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.abs

/**
 * Floating soundpad button shown during a call.
 * With "display over other apps" it floats over everything; without it, it still shows inside Discord.
 */
object Overlay {
    private const val PREFS = "jaxman.voicechanger.overlay"
    private const val TAG = "JaxmanOverlay"
    private val main = Handler(Looper.getMainLooper())

    /** Where a window gets added: over all apps, or only on top of Discord's own screen. */
    private class Host(val wm: WindowManager, val type: Int, val token: IBinder?)

    @Volatile private var view: View? = null
    @Volatile private var step = "not started"
    @Volatile private var runs = 0
    private var addedAt = 0L
    @Volatile private var failed = 0
    private var shownIn: Host? = null
    private var tick: Runnable? = null
    private var guard: Runnable? = null
    private var x = -1
    private var y = -1
    private var expanded = false
    @Volatile private var error = ""

    fun isOn(ctx: Context) = ctx.getSharedPreferences(PREFS, 0).getBoolean("on", false)

    /** What the settings row says under the switch. "" keeps the default text. */
    fun problem(ctx: Context): String = when {
        !isOn(ctx) -> ""
        !inCall(ctx) -> "No call detected (audio mode ${audio(ctx).mode}, mic off)"
        error.isNotEmpty() -> error
        !Settings.canDrawOverlays(ctx) -> "Shows only inside Discord until you allow \"display over other apps\""
        view?.isShown == true -> if (failed < 2) "Button is on screen at $x, $y" else "Button is shown only inside Discord (the over-apps window never attached)"
        else -> "Not shown yet. step=$step, runs=$runs, view=${view != null}, attached=${view?.isAttachedToWindow}, failed=$failed, waiting=${view?.isLayoutRequested}, parent=${view?.parent != null}, age=${SystemClock.uptimeMillis() - addedAt}ms"
    }

    /** Returns "" on success, or what the user needs to do. */
    fun set(ctx: Context, on: Boolean): String {
        ctx.getSharedPreferences(PREFS, 0).edit().putBoolean("on", on).apply()
        failed = 0
        sync(ctx)
        if (!on || Settings.canDrawOverlays(ctx)) return ""
        return runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + ctx.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            "Allow \"display over other apps\" to use the button outside Discord"
        }.getOrElse { "Allow \"display over other apps\" for Discord in Android settings" }
    }

    fun sync(ctx: Context) {
        val app = ctx.applicationContext
        val job = Runnable {
            if (guard == null) {
                val r = object : Runnable {
                    override fun run() {
                        refresh(app)
                        main.postDelayed(this, 1000)
                    }
                }
                guard = r
                main.postDelayed(r, 1000)
            }
            refresh(app)
        }
        // Run right away when already on the UI thread, otherwise hand it over.
        if (Looper.myLooper() == Looper.getMainLooper()) job.run()
        else if (!main.post(job)) step = "UI thread refused the job"
    }

    /** Removes it after any pending sync, for when the plugin is turned off. */
    fun shutdown(ctx: Context) {
        val app = ctx.applicationContext
        main.post {
            guard?.let { main.removeCallbacks(it) }
            guard = null
            remove(app)
        }
    }

    /** The one place that decides whether the window should exist. */
    private fun refresh(app: Context) {
        runs++
        step = "refresh"
        runCatching {
            if (!isOn(app) || !inCall(app)) {
                remove(app)
                return
            }
            val v = view
            val wantType = if (Settings.canDrawOverlays(app)) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else WindowManager.LayoutParams.TYPE_APPLICATION_PANEL
            // A window added a moment ago may not be attached yet, so only check attached ones.
            // Added but never attached after 2 seconds counts as a failed try.
            val dead = v != null && !v.isAttachedToWindow && SystemClock.uptimeMillis() - addedAt > 2000
            if (dead) failed++
            if (v?.isAttachedToWindow == true && shownIn?.type == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY) failed = 0
            // After two failed tries the button goes inside Discord's own window instead.
            val typeChanged = failed < 2 && shownIn?.type != wantType
            val stale = v == null || dead || typeChanged
            if (stale) {
                if (expanded) panel(app) else bubble(app)
            }
        }.onFailure { fail("Overlay failed", it) }
    }

    private fun fail(what: String, e: Throwable) {
        error = "$what: ${e.javaClass.simpleName}: ${e.message}"
        Log.e(TAG, what, e)
    }

    private fun host(app: Context): Host? {
        if (Settings.canDrawOverlays(app) && failed < 2) {
            val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            return Host(wm(app), type, null)
        }
        val act = VoicePanel.attachedActivity()?.takeIf { !it.isFinishing && !it.isDestroyed } ?: return null
        val token = act.window?.decorView?.windowToken ?: return null
        return Host(act.windowManager, WindowManager.LayoutParams.TYPE_APPLICATION_PANEL, token)
    }

    /** Swaps whatever is on screen for [v]. */
    private fun show(app: Context, v: View, width: Int, height: Int, atX: Int, atY: Int): WindowManager.LayoutParams {
        remove(app)
        step = "creating window"
        val h = host(app) ?: throw IllegalStateException("Discord's screen isn't ready")
        val p = WindowManager.LayoutParams(
            width, height, h.type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT,
        ).also { it.gravity = Gravity.TOP or Gravity.START; it.x = atX; it.y = atY; it.token = h.token }
        step = "addView"
        h.wm.addView(v, p)
        step = "added"
        view = v
        shownIn = h
        addedAt = SystemClock.uptimeMillis()
        error = ""
        return p
    }

    fun remove(ctx: Context) {
        tick?.let { main.removeCallbacks(it) }
        tick = null
        val v = view
        val h = shownIn
        view = null
        shownIn = null
        if (v != null && h != null) runCatching { h.wm.removeViewImmediate(v) }
            .onFailure { Log.w(TAG, "remove failed", it) }
    }

    /** The real size of the screen right now. */
    @Suppress("DEPRECATION")
    private fun screenSize(ctx: Context): Pair<Int, Int> {
        val display = (ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
            .getDisplay(Display.DEFAULT_DISPLAY)
        val m = DisplayMetrics().also { display.getRealMetrics(it) }
        return m.widthPixels to m.heightPixels
    }

    private fun audio(ctx: Context) = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** The setMode hook, the audio mode or a live mic: any one of them means a call. */
    private fun inCall(ctx: Context): Boolean {
        if (VoicePanel.isInCall) return true
        val mode = audio(ctx).mode
        return mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_IN_CALL ||
            runCatching { audio(ctx).activeRecordingConfigurations.isNotEmpty() }.getOrDefault(false)
    }

    private fun wm(ctx: Context) = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    private fun round(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = radius.toFloat() }

    private fun bubble(ctx: Context) {
        expanded = false
        val size = dp(ctx, 56)
        val (sw, sh) = screenSize(ctx)
        // First time: right edge, a third of the way down. Afterwards: where it was dragged, kept on screen.
        if (x < 0) { x = sw - size - dp(ctx, 8); y = sh / 3 }
        x = x.coerceIn(0, maxOf(0, sw - size))
        y = y.coerceIn(0, maxOf(0, sh - size * 2))
        val b = TextView(ctx).apply {
            text = "\u266B"
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = round(ACCENT, size / 2)
        }
        runCatching {
            val p = show(ctx, b, size, size, x, y)
            var downX = 0f
            var downY = 0f
            var dragged = false
            b.setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { downX = e.rawX - p.x; downY = e.rawY - p.y; dragged = false }
                    MotionEvent.ACTION_MOVE -> {
                        val nx = (e.rawX - downX).toInt()
                        val ny = (e.rawY - downY).toInt()
                        if (dragged || abs(nx - p.x) > dp(ctx, 8) || abs(ny - p.y) > dp(ctx, 8)) {
                            dragged = true
                            p.x = nx; p.y = ny; x = nx; y = ny
                            runCatching { shownIn?.wm?.updateViewLayout(b, p) }
                        }
                    }
                    MotionEvent.ACTION_UP -> if (!dragged) panel(ctx)
                }
                true
            }
        }.onFailure { fail("Android blocked the button", it) }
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
            fail("Couldn't open the soundpad", it)
        }
    }

    private fun openPanel(ctx: Context) {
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

        show(
            ctx, box, width, WindowManager.LayoutParams.WRAP_CONTENT,
            x.coerceIn(0, maxOf(0, screenWidth - width)),
            if (wide) dp(ctx, 8) else y.coerceIn(0, dp(ctx, 80)),
        )
        tick = update
        update.run()
    }
}
