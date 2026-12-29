package app.jaxman.voicechanger

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Saved sounds that play into the call. Each file is copied into Discord's storage, so it keeps working. */
object Soundpad {
    private const val PREFS = "jaxman.voicechanger.soundpad"
    private const val KEY = "pads"
    private const val MAX = 24

    private fun dir(ctx: Context) = File(ctx.filesDir, "jaxman-soundpad").apply { mkdirs() }

    fun list(ctx: Context): JSONArray =
        runCatching { JSONArray(ctx.getSharedPreferences(PREFS, 0).getString(KEY, "[]")) }.getOrElse { JSONArray() }

    private fun save(ctx: Context, pads: JSONArray) =
        ctx.getSharedPreferences(PREFS, 0).edit().putString(KEY, pads.toString()).apply()

    @Synchronized
    private fun add(ctx: Context, pad: JSONObject): Boolean {
        val pads = list(ctx)
        if (pads.length() >= MAX) return false
        save(ctx, pads.put(pad))
        return true
    }

    /** Copies the picked file in the background, then adds a button for it. */
    fun import(act: Activity, uri: Uri) {
        val app = act.applicationContext
        Thread {
            val file = File(dir(app), UUID.randomUUID().toString())
            runCatching {
                val name = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                    ?.substringBeforeLast('.') ?: "Sound"
                app.contentResolver.openInputStream(uri)!!.use { input -> file.outputStream().use { input.copyTo(it) } }
                val pad = JSONObject().put("name", name.take(24)).put("file", file.name).put("startMs", 0L).put("endMs", 0L)
                if (!add(app, pad)) file.delete()
            }.onFailure { file.delete() }
        }.start()
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, 0)

    /** The last sound played and where it got to. Survives closing the app. */
    fun last(ctx: Context): JSONObject = prefs(ctx).let { p ->
        JSONObject().put("index", p.getInt("lastIndex", -1)).put("name", p.getString("lastName", ""))
            .put("positionMs", p.getLong("lastPos", 0)).put("durationMs", p.getLong("lastDur", 0))
    }

    /** Loop and volume are remembered between app restarts. */
    fun restore(ctx: Context) {
        MusicPlayer.loop = prefs(ctx).getBoolean("loop", false)
        MusicPlayer.setVolume(prefs(ctx).getFloat("volume", 0.6f))
    }

    fun setLoop(ctx: Context, on: Boolean) {
        MusicPlayer.loop = on
        prefs(ctx).edit().putBoolean("loop", on).apply()
    }

    fun setVolume(ctx: Context, v: Float) {
        MusicPlayer.setVolume(v)
        prefs(ctx).edit().putFloat("volume", MusicPlayer.volume).apply()
    }

    fun resume(ctx: Context) {
        val l = last(ctx)
        val pos = l.getLong("positionMs")
        val dur = l.getLong("durationMs")
        play(ctx, l.getInt("index"), if (dur > 0 && pos >= dur - 1000) 0 else pos)
    }

    /** Moves the bar: seeks if that sound is loaded, otherwise starts it from there. */
    fun seek(ctx: Context, ms: Long) {
        val l = last(ctx)
        @Suppress("NAME_SHADOWING")
        val ms = ms.coerceAtLeast(list(ctx).optJSONObject(l.getInt("index"))?.optLong("startMs") ?: 0L)
        if (MusicPlayer.state != MusicPlayer.State.Idle && MusicPlayer.title == l.getString("name")) MusicPlayer.seek(ms)
        else play(ctx, l.getInt("index"), ms)
    }

    fun play(ctx: Context, i: Int, fromMs: Long = 0) {
        val p = list(ctx).optJSONObject(i) ?: return
        val file = File(dir(ctx), p.getString("file"))
        MusicPlayer.play(ctx, Uri.fromFile(file), p.getString("name"), p.optLong("startMs"), p.optLong("endMs"), fromMs)
        val app = ctx.applicationContext
        prefs(app).edit().putInt("lastIndex", i).putString("lastName", p.getString("name"))
            .putLong("lastPos", maxOf(fromMs, p.optLong("startMs"))).putLong("lastDur", 0).apply()
        var saved = 0L
        MusicPlayer.onProgress = {
            val now = System.currentTimeMillis()
            if (now - saved > 500) {
                saved = now
                prefs(app).edit().putLong("lastPos", MusicPlayer.positionMs).putLong("lastDur", MusicPlayer.durationMs).apply()
            }
        }
    }

    @Synchronized
    fun edit(ctx: Context, i: Int, name: String, startMs: Long, endMs: Long) {
        val pads = list(ctx)
        val p = pads.optJSONObject(i) ?: return
        p.put("name", name.trim().take(24).ifEmpty { p.getString("name") })
        p.put("startMs", startMs.coerceAtLeast(0)).put("endMs", endMs.coerceAtLeast(0))
        save(ctx, pads)
    }

    /** A second button for the same file, e.g. another part of a song. */
    fun copy(ctx: Context, i: Int): Boolean {
        val p = list(ctx).optJSONObject(i) ?: return false
        return add(ctx, JSONObject(p.toString()))
    }

    @Synchronized
    fun delete(ctx: Context, i: Int) {
        val pads = list(ctx)
        val gone = pads.optJSONObject(i) ?: return
        pads.remove(i)
        save(ctx, pads)
        prefs(ctx).edit().remove("lastIndex").remove("lastName").remove("lastPos").remove("lastDur").apply()
        val file = gone.getString("file")
        if ((0 until pads.length()).none { pads.getJSONObject(it).getString("file") == file }) File(dir(ctx), file).delete()
    }
}
