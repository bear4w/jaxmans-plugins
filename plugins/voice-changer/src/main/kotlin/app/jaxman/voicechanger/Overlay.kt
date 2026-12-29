package app.jaxman.voicechanger

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.abs

/** Floating soundpad button shown over other apps while you're in a call. */
object Overlay {
    private const val PREFS = "jaxman.voicechanger.overlay"
    private val main = Handler(Looper.getMainLooper())
    private var view: View? = null
    private var tick: Runnable? = null
    private var x = 0
    private var y = 300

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
            if (isOn(app) && VoicePanel.isInCall && Settings.canDrawOverlays(app)) {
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
        val b = TextView(ctx).apply {
            text = "\u266A"
            textSize = 24f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = round(Color.rgb(232, 67, 74), dp(ctx, 28))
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
        if (runCatching { wm(ctx).addView(b, p) }.isSuccess) view = b
    }

    private fun button(ctx: Context, label: String, onTap: () -> Unit) = Button(ctx).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = round(Color.rgb(60, 62, 70), dp(ctx, 10))
        setOnClickListener { onTap() }
    }

    private fun panel(ctx: Context) {
        remove(ctx)
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 12), dp(ctx, 12), dp(ctx, 12), dp(ctx, 12))
            background = round(Color.argb(240, 30, 31, 36), dp(ctx, 16))
        }
        val margin = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(ctx, 6) }
        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val pads = Soundpad.list(ctx)
        for (i in 0 until pads.length()) {
            list.addView(button(ctx, pads.getJSONObject(i).getString("name")) { Soundpad.play(ctx, i) }, margin)
        }
        if (pads.length() == 0) list.addView(TextView(ctx).apply { text = "Add sounds in Discord first"; setTextColor(Color.WHITE) })
        box.addView(ScrollView(ctx).apply { addView(list) }, LinearLayout.LayoutParams(-1, dp(ctx, 160)))

        val time = TextView(ctx).apply { setTextColor(Color.LTGRAY) }
        var dragging = false
        val bar = SeekBar(ctx).apply {
            progressTintList = ColorStateList.valueOf(Color.rgb(232, 67, 74))
            thumbTintList = ColorStateList.valueOf(Color.rgb(232, 67, 74))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(s: SeekBar) { dragging = false; Soundpad.seek(ctx, s.progress.toLong()) }
            })
        }
        box.addView(time)
        box.addView(bar, margin)

        val row = LinearLayout(ctx)
        val cell = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(ctx, 4) }
        row.addView(button(ctx, "Play / Pause") {
            if (MusicPlayer.state == MusicPlayer.State.Idle) Soundpad.resume(ctx) else MusicPlayer.togglePause()
        }, cell)
        row.addView(button(ctx, "Stop") { MusicPlayer.stop() }, cell)
        row.addView(button(ctx, "Close") { bubble(ctx) }, cell)
        box.addView(row)

        fun fmt(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)
        val update = object : Runnable {
            override fun run() {
                val l = Soundpad.last(ctx)
                val dur = l.getLong("durationMs")
                val pos = l.getLong("positionMs")
                bar.max = dur.toInt()
                if (!dragging) bar.progress = pos.toInt()
                time.text = l.getString("name") + "   " + fmt(pos) + " / " + fmt(dur)
                main.postDelayed(this, 400)
            }
        }
        val width = minOf(dp(ctx, 300), ctx.resources.displayMetrics.widthPixels - dp(ctx, 16))
        if (runCatching { wm(ctx).addView(box, params(width)) }.isSuccess) {
            view = box
            tick = update
            update.run()
        }
    }
}
