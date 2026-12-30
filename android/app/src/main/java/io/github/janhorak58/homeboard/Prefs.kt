package io.github.janhorak58.homeboard

import android.content.Context
import android.content.SharedPreferences
import android.webkit.CookieManager
import android.webkit.WebStorage

/** Settings the user made: the server and which room each Room widget shows. */
object Prefs {
    private const val FILE = "settings"
    private const val KEY_BASE = "base_url"
    private const val KEY_REFRESHING = "refreshing_since"
    private const val REFRESHING_MAX_MS = 60_000L

    private fun sp(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun baseUrl(ctx: Context): String? = sp(ctx).getString(KEY_BASE, null)?.takeIf { it.isNotBlank() }

    /**
     * Saves the server. A different server means a different login, so cookies, web storage
     * and the widget cache are wiped. Returns true when the server changed.
     */
    fun setBaseUrl(ctx: Context, base: String): Boolean {
        val old = baseUrl(ctx)
        if (old == base) return false
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
        Cache.clear(ctx)
        sp(ctx).edit().putString(KEY_BASE, base).apply()
        return true
    }

    fun roomFor(ctx: Context, widgetId: Int): Int? {
        val s = sp(ctx)
        val key = "widget_room_$widgetId"
        return if (s.contains(key)) s.getInt(key, -1) else null
    }

    fun setRoomFor(ctx: Context, widgetId: Int, roomId: Int) {
        sp(ctx).edit().putInt("widget_room_$widgetId", roomId).apply()
    }

    fun forgetWidget(ctx: Context, widgetId: Int) {
        sp(ctx).edit().remove("widget_room_$widgetId").apply()
    }

    fun setRefreshing(ctx: Context, on: Boolean) {
        sp(ctx).edit().putLong(KEY_REFRESHING, if (on) System.currentTimeMillis() else 0L).apply()
    }

    /** True for a short while after the refresh button was pressed, until the job finishes. */
    fun isRefreshing(ctx: Context): Boolean {
        val since = sp(ctx).getLong(KEY_REFRESHING, 0L)
        return since > 0 && System.currentTimeMillis() - since < REFRESHING_MAX_MS
    }
}

enum class Status { UNKNOWN, OK, ERROR, SIGNED_OUT }

/** Last good data for the widgets, so they can show old values with their time when offline. */
object Cache {
    private const val FILE = "cache"

    private fun sp(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun status(ctx: Context): Status =
        runCatching { Status.valueOf(sp(ctx).getString("status", null) ?: "UNKNOWN") }.getOrDefault(Status.UNKNOWN)

    fun setStatus(ctx: Context, status: Status) {
        sp(ctx).edit().putString("status", status.name).apply()
    }

    fun saveRooms(ctx: Context, json: String, atMs: Long) {
        sp(ctx).edit().putString("rooms", json).putLong("rooms_at", atMs).putString("status", Status.OK.name).apply()
    }

    class Cached<T>(val value: T, val fetchedAt: Long)

    fun rooms(ctx: Context): Cached<RoomsData>? {
        val s = sp(ctx)
        val data = Parse.rooms(s.getString("rooms", null)) ?: return null
        return Cached(data, s.getLong("rooms_at", 0))
    }

    fun saveHistory(ctx: Context, roomId: Int, json: String, atMs: Long) {
        sp(ctx).edit().putString("hist_$roomId", json).putLong("hist_at_$roomId", atMs).apply()
    }

    fun history(ctx: Context, roomId: Int): Cached<History>? {
        val s = sp(ctx)
        val h = Parse.history(s.getString("hist_$roomId", null)) ?: return null
        return Cached(h, s.getLong("hist_at_$roomId", 0))
    }

    /** Drops cached histories of rooms no widget shows any more. */
    fun pruneHistory(ctx: Context, keep: Set<Int>) {
        val s = sp(ctx)
        val e = s.edit()
        for (k in s.all.keys) {
            val id = k.removePrefix("hist_at_").removePrefix("hist_").toIntOrNull() ?: continue
            if (k.startsWith("hist_") && id !in keep) e.remove(k)
        }
        e.apply()
    }

    fun clear(ctx: Context) {
        sp(ctx).edit().clear().apply()
    }

    fun markSignedOut(ctx: Context) {
        sp(ctx).edit().clear().putString("status", Status.SIGNED_OUT.name).apply()
    }
}
