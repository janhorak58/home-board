package io.github.janhorak58.homeboard

import android.content.Context
import android.webkit.CookieManager
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

sealed interface Fetch<out T> {
    class Ok<T>(val value: T, val raw: String) : Fetch<T>
    data object NotConfigured : Fetch<Nothing>
    data object SignedOut : Fetch<Nothing>
    class Error(val message: String) : Fetch<Nothing>
}

/** Reads the room data from the server with the cookie the WebView got at sign-in. */
object BoardClient {
    private const val TIMEOUT_MS = 10_000
    private const val MAX_BYTES = 256 * 1024

    fun sessionCookie(ctx: Context): String? {
        val base = Prefs.baseUrl(ctx) ?: return null
        return CookieManager.getInstance().getCookie(base + "api/rooms")?.takeIf { it.isNotBlank() }
    }

    fun fetchRooms(ctx: Context): Fetch<RoomsData> =
        get(ctx, "api/rooms") { Parse.rooms(it) }

    fun fetchHistory(ctx: Context, roomId: Int): Fetch<History> =
        get(ctx, "api/history?room=$roomId&range=24h") { Parse.history(it) }

    private fun <T : Any> get(ctx: Context, path: String, parse: (String) -> T?): Fetch<T> {
        val base = Prefs.baseUrl(ctx) ?: return Fetch.NotConfigured
        val cookie = sessionCookie(ctx) ?: return Fetch.SignedOut
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(base + path).openConnection() as HttpURLConnection
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Cookie", cookie)
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "HomeBoardApp/${BuildConfig.VERSION_NAME}")
            when (val code = conn.responseCode) {
                in 200..299 -> {
                    val body = readLimited(conn) ?: return Fetch.Error("Response too large")
                    val value = parse(body) ?: return Fetch.Error("Unexpected data")
                    Fetch.Ok(value, body)
                }
                401 -> Fetch.SignedOut
                in 300..399 ->
                    // A redirect to the login page means the session is gone.
                    if (conn.getHeaderField("Location")?.contains("login") == true) {
                        Fetch.SignedOut
                    } else {
                        Fetch.Error("Redirect")
                    }
                else -> Fetch.Error("HTTP $code")
            }
        } catch (e: IOException) {
            Fetch.Error(e.message ?: "Network error")
        } catch (e: RuntimeException) {
            Fetch.Error(e.message ?: "Error")
        } finally {
            conn?.disconnect()
        }
    }

    /** Reads at most [MAX_BYTES]. Returns null when the body is bigger. */
    private fun readLimited(conn: HttpURLConnection): String? {
        val out = ByteArrayOutputStream()
        conn.inputStream.use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > MAX_BYTES) return null
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }
}

/** The check the setup screen makes: does this address answer like Home Board? */
object Health {
    private const val TIMEOUT_MS = 10_000
    private const val MAX_HOPS = 3

    /** Returns null when the server is fine, else the string resource of the error to show. */
    fun check(base: String): Int? {
        var url = URL(base + "healthz")
        var hops = 0
        while (true) {
            var conn: HttpURLConnection? = null
            try {
                conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", "HomeBoardApp/${BuildConfig.VERSION_NAME}")
                val code = conn.responseCode
                if (code in 300..399) {
                    if (++hops > MAX_HOPS) return R.string.err_redirect
                    val loc = conn.getHeaderField("Location") ?: return R.string.err_not_board
                    val next = URL(url, loc)
                    // Only follow a redirect that stays on the same origin.
                    if (next.protocol != url.protocol || next.host != url.host || next.port != url.port) {
                        return R.string.err_redirect
                    }
                    url = next
                    continue
                }
                if (code != 200) return R.string.err_not_board
                val body = conn.inputStream.use { s ->
                    val buf = ByteArray(64)
                    var n = 0
                    while (n < buf.size) {
                        val r = s.read(buf, n, buf.size - n)
                        if (r < 0) break
                        n += r
                    }
                    String(buf, 0, n, Charsets.UTF_8)
                }.trim()
                return if (body == "ok") null else R.string.err_not_board
            } catch (_: java.net.UnknownHostException) {
                return R.string.err_unknown_host
            } catch (_: javax.net.ssl.SSLException) {
                return R.string.err_ssl
            } catch (_: java.net.SocketTimeoutException) {
                return R.string.err_timeout
            } catch (_: IOException) {
                return R.string.err_connect
            } finally {
                conn?.disconnect()
            }
        }
    }
}
