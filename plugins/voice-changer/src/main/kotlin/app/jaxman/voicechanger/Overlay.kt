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
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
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
    private var watching = false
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
            remove(app)
        }
    }

    /** Rebuilds whatever is showing when the screen rotates or changes size. */
    private fun watch(app: Context) {
        if (watching) return
        watching = true
        app.registerComponentCallbacks(object : ComponentCallbacks {
            override fun onConfigurationChanged(c: Configuration) {
                // Wait a moment so the new screen size is in place.
                main.postDelayed({ if (view != null) { if (expanded) panel(app) else bubble(app) } }, 250)
            }
            override fun onLowMemory() {}
        })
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
        view?.let { v -> runCatching { wm(ctx).removeView(v) } }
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
        x = x.coerceIn(0, maxOf(0, ctx.resources.displayMetrics.widthPixels - dp(ctx, 52)))
        y = y.coerceIn(0, maxOf(0, ctx.resources.displayMetrics.heightPixels - dp(ctx, 52)))
        val b = TextView(ctx).apply {
            text = "\u266A"
            textSize = 24f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = round(CARD, dp(ctx, 26)).apply { setStroke(dp(ctx, 2), Color.WHITE) }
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

    private val ON = Color.WHITE
    private val CARD = Color.argb(240, 8, 8, 9)
    private val LINE = Color.argb(38, 255, 255, 255)
    private val TILE = Color.argb(20, 255, 255, 255)

    /** A rounded tappable label. A plain TextView, so nothing gets clipped by button padding. */
    /** White when active (black text), otherwise a faint outlined box. */
    private fun paint(v: TextView, on: Boolean, radius: Int) {
        v.background = round(if (on) ON else TILE, dp(v.context, radius)).apply { if (!on) setStroke(dp(v.context, 1), LINE) }
        v.setTextColor(if (on) Color.BLACK else Color.WHITE)
    }

    private fun chip(ctx: Context, label: String, color: Int, radius: Int, onTap: () -> Unit) = TextView(ctx).apply {
        text = label
        textSize = 14f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setPadding(dp(ctx, 12), 0, dp(ctx, 12), 0)
        background = round(color, dp(ctx, radius))
        setOnClickListener { onTap() }
    }

    private fun panel(ctx: Context) {
        remove(ctx)
        expanded = true
        val screen = ctx.resources.displayMetrics
        val wide = screen.widthPixels > screen.heightPixels
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 16), dp(ctx, 12), dp(ctx, 16), dp(ctx, 16))
            background = round(CARD, dp(ctx, 12)).apply { setStroke(dp(ctx, 1), LINE) }
        }

        val header = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(ctx).apply {
            text = "SOUNDPAD"
            textSize = 12f
            letterSpacing = 0.14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(chip(ctx, "\u2715", TILE, 6) { bubble(ctx) }, LinearLayout.LayoutParams(dp(ctx, 32), dp(ctx, 32)))
        box.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(ctx, 10) })
        box.addView(View(ctx).apply { setBackgroundColor(LINE) }, LinearLayout.LayoutParams(-1, dp(ctx, 1)).apply { bottomMargin = dp(ctx, 10) })

        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val pads = Soundpad.list(ctx)
        val rows = (0 until pads.length()).map { i ->
            chip(ctx, pads.getJSONObject(i).getString("name"), TILE, 8) { Soundpad.play(ctx, i) }.also {
                it.gravity = Gravity.CENTER_VERTICAL or Gravity.START
                list.addView(it, LinearLayout.LayoutParams(-1, dp(ctx, 40)).apply { bottomMargin = dp(ctx, 6) })
            }
        }
        if (rows.isEmpty()) list.addView(TextView(ctx).apply { text = "Add sounds in Discord first"; setTextColor(Color.LTGRAY) })
        // Fits the screen in landscape games too.
        val room = screen.heightPixels - dp(ctx, if (wide) 130 else 310)
        val listHeight = minOf(dp(ctx, 46) * maxOf(rows.size, 1), dp(ctx, 230), maxOf(room, dp(ctx, 46)))
        box.addView(ScrollView(ctx).apply { addView(list) }, LinearLayout.LayoutParams(-1, listHeight))

        val name = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        box.addView(name, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(ctx, 8) })

        var dragging = false
        val bar = SeekBar(ctx).apply {
            progressTintList = ColorStateList.valueOf(ON)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = ColorStateList.valueOf(Color.GRAY)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(s: SeekBar) { dragging = false; Soundpad.seek(ctx, s.progress.toLong()) }
            })
        }
        box.addView(bar, LinearLayout.LayoutParams(-1, dp(ctx, 36)))

        val times = LinearLayout(ctx)
        val now = TextView(ctx).apply { textSize = 12f; setTextColor(Color.LTGRAY) }
        val total = TextView(ctx).apply { textSize = 12f; setTextColor(Color.LTGRAY); gravity = Gravity.END }
        times.addView(now, LinearLayout.LayoutParams(0, -2, 1f))
        times.addView(total, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(times)

        fun jump(by: Long) = Soundpad.seek(ctx, Soundpad.last(ctx).getLong("positionMs") + by)
        val controls = LinearLayout(ctx).apply { gravity = Gravity.CENTER }
        fun control(label: String, color: Int, size: Int, onTap: () -> Unit) = chip(ctx, label, color, size / 2, onTap).also {
            it.setPadding(0, 0, 0, 0)
            controls.addView(it, LinearLayout.LayoutParams(dp(ctx, size), dp(ctx, size)).apply { marginStart = dp(ctx, 4); marginEnd = dp(ctx, 4) })
        }
        control("\u221210", TILE, 42) { jump(-10000) }
        val play = control("\u25B6\uFE0E", TILE, 54) {
            if (MusicPlayer.state == MusicPlayer.State.Idle) Soundpad.resume(ctx) else MusicPlayer.togglePause()
        }
        paint(play, true, 27)
        control("+10", TILE, 42) { jump(10000) }
        control("\u25A0", TILE, 42) { MusicPlayer.stop() }
        val loop = control("\u27F3", TILE, 42) {}
        paint(loop, MusicPlayer.loop, 21)
        loop.setOnClickListener {
            Soundpad.setLoop(ctx, !MusicPlayer.loop)
            paint(loop, MusicPlayer.loop, 21)
        }
        box.addView(controls, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(ctx, 8) })

        val percent = TextView(ctx).apply { textSize = 12f; setTextColor(Color.LTGRAY) }
        fun showVolume(v: Int) { percent.text = "Volume $v%" }
        showVolume((MusicPlayer.volume * 100).toInt())
        val volume = SeekBar(ctx).apply {
            max = 200
            progress = (MusicPlayer.volume * 100).toInt()
            progressTintList = ColorStateList.valueOf(ON)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, fromUser: Boolean) {
                    if (fromUser) { Soundpad.setVolume(ctx, v / 100f); showVolume(v) }
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        box.addView(percent, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(ctx, 8) })
        box.addView(volume, LinearLayout.LayoutParams(-1, dp(ctx, 32)))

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
                    rows.forEachIndexed { i, row -> paint(row, i == index, 8) }
                }
                bar.max = dur.toInt()
                if (!dragging) bar.progress = pos.toInt()
                name.text = l.getString("name")
                now.text = fmt(pos)
                total.text = fmt(dur)
                play.text = if (MusicPlayer.state == MusicPlayer.State.Playing) "\u275A\u275A" else "\u25B6\uFE0E"
                main.postDelayed(this, 300)
            }
        }
        // Landscape: sounds on the left, player on the right, so nothing runs off the bottom.
        if (wide) {
            val children = (0 until box.childCount).map { box.getChildAt(it) }
            box.removeAllViews()
            box.orientation = LinearLayout.HORIZONTAL
            val left = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            val right = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            val split = children.indexOf(name)
            children.forEachIndexed { i, child -> (if (i < split) left else right).addView(child) }
            box.addView(left, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(ctx, 14) })
            box.addView(right, LinearLayout.LayoutParams(dp(ctx, 270), -2))
        }
        val width = minOf(dp(ctx, if (wide) 540 else 300), screen.widthPixels - dp(ctx, 16))
        val p = params(width).also { it.x = x.coerceIn(0, maxOf(0, screen.widthPixels - width)); it.y = if (wide) dp(ctx, 8) else minOf(y, dp(ctx, 80)) }
        if (runCatching { wm(ctx).addView(box, p) }.isSuccess) {
            view = box
            tick = update
            update.run()
        }
    }
}
