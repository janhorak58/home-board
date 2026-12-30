package io.github.janhorak58.homeboard

import java.net.URI
import java.net.URISyntaxException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

// Pure logic. No Android classes in this file, so it runs in plain JVM unit tests.

object UrlRules {
    enum class Reason { EMPTY, INVALID, NOT_HTTPS, USERINFO }

    sealed interface Normalized {
        data class Ok(val base: String) : Normalized
        data class Bad(val reason: Reason) : Normalized
    }

    private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")

    /**
     * Turns what the user typed into a base URL that ends with a slash.
     * Adds https:// when there is no scheme, drops query, fragment and a trailing "login".
     * Only https is allowed. With [allowLocalHttp] plain http is also fine for localhost.
     */
    fun normalizeServer(input: String, allowLocalHttp: Boolean): Normalized {
        var s = input.trim()
        if (s.isEmpty()) return Normalized.Bad(Reason.EMPTY)
        if (s.any { it.isWhitespace() || it == '\\' || it.isISOControl() }) return Normalized.Bad(Reason.INVALID)
        if (!SCHEME.containsMatchIn(s)) s = "https://$s"

        val uri = try {
            URI(s)
        } catch (_: URISyntaxException) {
            return Normalized.Bad(Reason.INVALID)
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return Normalized.Bad(Reason.INVALID)
        val host = uri.host?.lowercase(Locale.ROOT) ?: return Normalized.Bad(Reason.INVALID)
        if (host.isEmpty()) return Normalized.Bad(Reason.INVALID)
        if (uri.rawUserInfo != null) return Normalized.Bad(Reason.USERINFO)

        val httpOk = scheme == "http" && allowLocalHttp && host == "localhost"
        if (scheme != "https" && !httpOk) return Normalized.Bad(Reason.NOT_HTTPS)

        val decodedSegments = (uri.path ?: "").split('/').filter { it.isNotEmpty() }
        if (decodedSegments.any { it == "." || it == ".." }) return Normalized.Bad(Reason.INVALID)
        val segments = (uri.rawPath ?: "").split('/').filter { it.isNotEmpty() }.toMutableList()
        if (segments.lastOrNull().equals("login", ignoreCase = true)) segments.removeAt(segments.lastIndex)

        val port = if (uri.port >= 0) ":${uri.port}" else ""
        val path = if (segments.isEmpty()) "/" else "/" + segments.joinToString("/") + "/"
        return Normalized.Ok("$scheme://$host$port$path")
    }

    private fun effectivePort(u: URI): Int = when {
        u.port >= 0 -> u.port
        u.scheme.equals("https", ignoreCase = true) -> 443
        u.scheme.equals("http", ignoreCase = true) -> 80
        else -> -1
    }

    private fun parse(url: String): URI? = try {
        URI(url)
    } catch (_: URISyntaxException) {
        null
    }

    /** True when [url] has the same origin as [base] and sits under the base path. */
    fun isInApp(base: String, url: String?): Boolean {
        if (url.isNullOrEmpty()) return false
        if (url.any { it.isWhitespace() || it == '\\' || it.isISOControl() }) return false
        val b = parse(base) ?: return false
        val u = parse(url) ?: return false
        val bHost = b.host?.lowercase(Locale.ROOT) ?: return false
        val uHost = u.host?.lowercase(Locale.ROOT) ?: return false
        if (u.rawUserInfo != null) return false
        if (!b.scheme.equals(u.scheme, ignoreCase = true)) return false
        if (bHost != uHost || effectivePort(b) != effectivePort(u)) return false

        val path = u.path?.ifEmpty { "/" } ?: return false
        if (path.split('/').any { it == ".." || it == "." }) return false
        var basePath = b.path ?: return false
        if (!basePath.endsWith("/")) basePath += "/"
        return path.startsWith(basePath) || "$path/" == basePath
    }

    fun isSettingsLink(url: String?): Boolean {
        val u = url?.let { parse(it) } ?: return false
        return u.scheme.equals("homeboard", ignoreCase = true) &&
            u.host.equals("settings", ignoreCase = true) &&
            (u.path.isNullOrEmpty() || u.path == "/") && u.rawUserInfo == null
    }

    fun isWebLink(url: String?): Boolean {
        val scheme = url?.let { parse(it) }?.scheme?.lowercase(Locale.ROOT)
        return scheme == "http" || scheme == "https"
    }

    fun roomUrl(base: String, roomId: Int): String = "${base}#room=$roomId"
}

data class Room(
    val id: Int,
    val name: String,
    val temperature: Double?,
    val target: Double?,
    val heating: Boolean?,
    val ts: Long,
    val age: Long,
)

data class RoomsData(
    val now: Long,
    val timezone: String,
    val lastUpdate: Long?,
    val rooms: List<Room>,
)

class History(
    val t: List<Long>,
    val temperature: List<Double?>,
    val target: List<Double?>,
    val heating: List<Double?>,
)

object Parse {
    private fun num(o: JSONObject, key: String): Double? {
        if (o.isNull(key)) return null
        val v = o.optDouble(key, Double.NaN)
        return if (v.isNaN() || v.isInfinite()) null else v
    }

    private fun series(a: JSONArray?, n: Int): List<Double?> = List(n) { i ->
        if (a == null || i >= a.length() || a.isNull(i)) {
            null
        } else {
            a.optDouble(i, Double.NaN).takeIf { !it.isNaN() && !it.isInfinite() }
        }
    }

    fun rooms(text: String?): RoomsData? {
        if (text.isNullOrBlank()) return null
        return try {
            val o = JSONObject(text)
            val arr = o.optJSONArray("rooms") ?: return null
            val rooms = ArrayList<Room>(arr.length())
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                if (!r.has("id") || r.isNull("id")) continue
                val id = r.optInt("id", Int.MIN_VALUE)
                if (id == Int.MIN_VALUE) continue
                rooms += Room(
                    id = id,
                    name = r.optString("name", "").ifBlank { "Room $id" },
                    temperature = num(r, "temperature"),
                    target = num(r, "target"),
                    heating = if (r.isNull("heating")) null else r.optBoolean("heating"),
                    ts = r.optLong("ts", 0),
                    age = r.optLong("age", 0),
                )
            }
            val tz = o.optString("timezone", "").let { name ->
                try {
                    ZoneId.of(name)
                    name
                } catch (_: Exception) {
                    "UTC"
                }
            }
            RoomsData(
                now = o.optLong("now", 0),
                timezone = tz,
                lastUpdate = if (o.isNull("last_update")) null else o.optLong("last_update"),
                rooms = rooms,
            )
        } catch (_: JSONException) {
            null
        }
    }

    fun history(text: String?): History? {
        if (text.isNullOrBlank()) return null
        return try {
            val o = JSONObject(text)
            val ts = o.optJSONArray("t") ?: return null
            val n = ts.length()
            History(
                t = List(n) { ts.optLong(it) },
                temperature = series(o.optJSONArray("temperature"), n),
                target = series(o.optJSONArray("target"), n),
                heating = series(o.optJSONArray("heating"), n),
            )
        } catch (_: JSONException) {
            null
        }
    }
}

object Format {
    /** `21.7°`, or an en dash for no value. */
    fun temp(v: Double?): String {
        if (v == null) return "–"
        var r = Math.round(v * 10) / 10.0
        if (r == 0.0) r = 0.0 // no negative zero
        return String.format(Locale.ROOT, "%.1f°", r)
    }

    fun target(v: Double?): String = if (v == null) "" else "→ " + temp(v)

    /** HH:mm in the given zone. */
    fun clock(epochSeconds: Long, zone: String): String {
        val z = try {
            ZoneId.of(zone)
        } catch (_: Exception) {
            ZoneId.systemDefault()
        }
        return DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT).withZone(z).format(Instant.ofEpochSecond(epochSeconds))
    }

    /** The time of the newest reading, or null when the server has none. */
    fun readingTime(data: RoomsData): String? {
        val t = data.lastUpdate ?: data.rooms.maxOfOrNull { it.ts }?.takeIf { it > 0 } ?: return null
        return clock(t, data.timezone)
    }
}

object Freshness {
    const val STALE_SECONDS = 300L
    const val CACHE_STALE_MS = 30 * 60 * 1000L

    /** Stale when the last reading was over 5 minutes old at fetch time, or the cache is over 30 minutes old. */
    fun isStale(data: RoomsData, fetchedAtMs: Long, nowMs: Long): Boolean {
        val last = data.lastUpdate ?: return true
        if (data.now - last > STALE_SECONDS) return true
        return nowMs - fetchedAtMs > CACHE_STALE_MS
    }
}

object WidgetMath {
    enum class CellStyle { TWO_LINE, ONE_LINE }

    /**
     * How the "All rooms" widget lays out its cells.
     * [more] is the number of rooms that do not fit. When there is no header the last cell shows "+N more".
     */
    data class AllLayout(
        val header: Boolean,
        val style: CellStyle,
        val cols: Int,
        val rows: Int,
        val showTarget: Boolean,
        val shown: Int,
        val more: Int,
    )

    private const val PAD = 6f
    private const val HEADER = 32f
    private const val FOOTER = 14f
    private const val ROW_TWO = 38f
    private const val ROW_ONE = 24f
    private const val ROW_ROOMY = 50f
    private const val MIN_W_TWO = 104f
    private const val MIN_W_ONE = 118f
    private const val TARGET_W_ONE = 176f
    private const val BALANCED_W = 150f
    const val MAX_COLS = 3

    fun chooseAll(widthDp: Float, heightDp: Float, rooms: Int): AllLayout {
        val header = heightDp >= 84f
        val bodyH = heightDp - 2 * PAD - if (header) HEADER else 0f
        val innerW = widthDp - 2 * PAD
        val maxCols = if (header) 2 else MAX_COLS

        class Cand(val style: CellStyle, val cols: Int, val rows: Int, val shown: Int, val showTarget: Boolean)

        fun build(withFooter: Boolean): List<Cand> {
            val out = ArrayList<Cand>()
            val h = if (withFooter && header) bodyH - FOOTER else bodyH
            for (style in CellStyle.values()) {
                val rowH = if (style == CellStyle.TWO_LINE) ROW_TWO else ROW_ONE
                val minW = if (style == CellStyle.TWO_LINE) MIN_W_TWO else MIN_W_ONE
                for (cols in 1..maxCols) {
                    val cellW = innerW / cols
                    if (cellW < minW && cols > 1) continue
                    val rows = (h / rowH).toInt()
                    if (rows < 1) continue
                    val cap = rows * cols
                    out += Cand(style, cols, rows, minOf(cap, rooms), style == CellStyle.TWO_LINE || cellW >= TARGET_W_ONE)
                }
            }
            return out
        }

        val all = build(false)
        val fits = all.filter { it.rows * it.cols >= rooms }
        // Take the most readable style that fits, then spread it over as many columns as stay roomy.
        val fit = fits.firstOrNull()?.let { first ->
            fits.filter { it.style == first.style && innerW / it.cols >= BALANCED_W }.maxByOrNull { it.cols } ?: first
        }
        val c = fit ?: build(true).let { list -> list.maxByOrNull { it.rows * it.cols } ?: all.firstOrNull() }
        if (c == null) return AllLayout(header, CellStyle.ONE_LINE, 1, 1, false, minOf(1, rooms), maxOf(0, rooms - 1))
        var shown = minOf(c.rows * c.cols, rooms)
        if (!header && shown < rooms) shown = maxOf(shown - 1, 0) // the last cell says "+N more"
        return AllLayout(header, c.style, c.cols, c.rows, c.showTarget, shown, rooms - shown)
    }

    /** True when each row is high enough for the larger text. */
    fun isRoomy(heightDp: Float, header: Boolean, rows: Int): Boolean =
        (heightDp - 2 * PAD - if (header) HEADER else 0f) / rows >= ROW_ROOMY

    data class RoomLayout(val wide: Boolean, val sparkline: Boolean)

    fun chooseRoom(widthDp: Float, heightDp: Float): RoomLayout {
        val wide = heightDp < 104f
        return RoomLayout(wide, !wide && heightDp >= 140f && widthDp >= 100f)
    }

    /** Value range for the sparkline. Always at least [minSpan] degrees so 0.1 steps stay flat. */
    fun sparkRange(temps: List<Double?>, targets: List<Double?>, minSpan: Double = 4.0): Pair<Double, Double>? {
        val tv = temps.filterNotNull()
        if (tv.isEmpty()) return null
        val all = tv + targets.filterNotNull()
        var lo = all.min()
        var hi = all.max()
        if (hi - lo < minSpan) {
            val mid = (hi + lo) / 2
            lo = mid - minSpan / 2
            hi = mid + minSpan / 2
        }
        return lo to hi
    }
}
