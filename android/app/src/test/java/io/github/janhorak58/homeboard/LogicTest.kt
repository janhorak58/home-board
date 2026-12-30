package io.github.janhorak58.homeboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogicTest {
    private fun norm(s: String, localHttp: Boolean = false) = UrlRules.normalizeServer(s, localHttp)
    private fun ok(s: String, localHttp: Boolean = false): String =
        (norm(s, localHttp) as UrlRules.Normalized.Ok).base

    private fun bad(s: String, localHttp: Boolean = false): UrlRules.Reason =
        (norm(s, localHttp) as UrlRules.Normalized.Bad).reason

    @Test
    fun normalizeAddsSchemeAndSlash() {
        assertEquals("https://home.example.com/", ok("home.example.com"))
        assertEquals("https://home.example.com/", ok("  HOME.example.com/  "))
        assertEquals("https://home.example.com:8443/app/home-board/", ok("home.example.com:8443/app/home-board"))
    }

    @Test
    fun normalizeStripsQueryFragmentAndLogin() {
        assertEquals("https://h.example/app/", ok("https://h.example/app/login?next=/x#room=1"))
        assertEquals("https://h.example/app/", ok("https://h.example/app/login/"))
        assertEquals("https://h.example/", ok("https://h.example/login"))
        assertEquals("https://h.example/loginx/", ok("https://h.example/loginx"))
    }

    @Test
    fun normalizeRejectsUnsafeInput() {
        assertEquals(UrlRules.Reason.EMPTY, bad("   "))
        assertEquals(UrlRules.Reason.NOT_HTTPS, bad("http://home.example.com"))
        assertEquals(UrlRules.Reason.NOT_HTTPS, bad("ftp://home.example.com"))
        assertEquals(UrlRules.Reason.USERINFO, bad("https://host@evil.com"))
        assertEquals(UrlRules.Reason.USERINFO, bad("https://user:pw@host"))
        assertEquals(UrlRules.Reason.INVALID, bad("https://host/../admin"))
        assertEquals(UrlRules.Reason.INVALID, bad("https://host/%2e%2e/admin"))
        assertEquals(UrlRules.Reason.INVALID, bad("javascript:alert(1)"))
        assertEquals(UrlRules.Reason.INVALID, bad("two words"))
        assertEquals(UrlRules.Reason.INVALID, bad("https://"))
    }

    @Test
    fun plainHttpOnlyForLocalhostInDebug() {
        assertEquals("http://localhost:8077/", ok("http://localhost:8077", localHttp = true))
        assertEquals(UrlRules.Reason.NOT_HTTPS, bad("http://localhost:8077", localHttp = false))
        assertEquals(UrlRules.Reason.NOT_HTTPS, bad("http://home.example.com", localHttp = true))
        assertEquals(UrlRules.Reason.NOT_HTTPS, bad("http://localhost.evil.com", localHttp = true))
    }

    private val base = "https://host.example/app/home-board/"

    @Test
    fun inAppAcceptsBasePathAndBelow() {
        assertTrue(UrlRules.isInApp(base, "https://host.example/app/home-board/"))
        assertTrue(UrlRules.isInApp(base, "https://host.example/app/home-board"))
        assertTrue(UrlRules.isInApp(base, "https://host.example/app/home-board/login?x=1#room=2"))
        assertTrue(UrlRules.isInApp(base, "HTTPS://HOST.example:443/app/home-board/api/rooms"))
        assertTrue(UrlRules.isInApp("https://host.example/", "https://host.example/anything"))
    }

    @Test
    fun inAppRejectsLookalikes() {
        assertFalse(UrlRules.isInApp(base, "https://host.example/app/home-boardX/"))
        assertFalse(UrlRules.isInApp(base, "https://host.example/app/home-boardX"))
        assertFalse(UrlRules.isInApp(base, "https://host.example/app/"))
        assertFalse(UrlRules.isInApp(base, "https://host.example/"))
        assertFalse(UrlRules.isInApp("https://host.example/", "https://host.example.evil.com/"))
        assertFalse(UrlRules.isInApp("https://host.example/", "https://evil.com/host.example/"))
        assertFalse(UrlRules.isInApp("https://host.example/", "http://host.example/"))
        assertFalse(UrlRules.isInApp("https://host.example/", "https://host.example:8443/"))
        assertFalse(UrlRules.isInApp("https://host.example/", "https://sub.host.example/"))
    }

    @Test
    fun inAppRejectsUserinfoTricks() {
        assertFalse(UrlRules.isInApp("https://host/", "https://host@evil.com/"))
        assertFalse(UrlRules.isInApp("https://host/", "https://host:pw@host/"))
        assertFalse(UrlRules.isInApp("https://host/", "https://evil.com\\@host/"))
        assertFalse(UrlRules.isInApp("https://host/", "https://host%2F@evil.com/"))
    }

    @Test
    fun inAppRejectsTraversalAndJunk() {
        assertFalse(UrlRules.isInApp(base, "https://host.example/app/home-board/../secret"))
        assertFalse(UrlRules.isInApp(base, "https://host.example/app/home-board/%2e%2e/secret"))
        assertFalse(UrlRules.isInApp(base, "https://host.example/app/home-board/%2E%2E%2Fsecret"))
        assertFalse(UrlRules.isInApp(base, "https://host.example/app/home-board\\..\\x"))
        assertFalse(UrlRules.isInApp(base, "https://host.example/app/home-board/ x"))
        assertFalse(UrlRules.isInApp(base, "javascript:alert(1)"))
        assertFalse(UrlRules.isInApp(base, "data:text/html,hi"))
        assertFalse(UrlRules.isInApp(base, "homeboard://settings"))
        assertFalse(UrlRules.isInApp(base, null))
        assertFalse(UrlRules.isInApp(base, ""))
    }

    @Test
    fun settingsLink() {
        assertTrue(UrlRules.isSettingsLink("homeboard://settings"))
        assertTrue(UrlRules.isSettingsLink("homeboard://settings/"))
        assertFalse(UrlRules.isSettingsLink("homeboard://settings.evil"))
        assertFalse(UrlRules.isSettingsLink("homeboard://other"))
        assertFalse(UrlRules.isSettingsLink("https://settings/"))
    }

    private val roomsJson = """
        {"now":1000000,"timezone":"Europe/Warsaw","last_update":999900,"rooms":[
          {"id":1,"name":"Salon","temperature":21.7,"target":21.5,"heating":true,"ts":999900,"age":100},
          {"id":2,"name":"Łazienka pod","temperature":null,"target":null,"heating":null,"ts":0,"age":0},
          {"name":"no id"},
          {"id":3,"temperature":-0.04}
        ]}
    """.trimIndent()

    @Test
    fun parsesRoomsWithNulls() {
        val d = Parse.rooms(roomsJson)
        assertNotNull(d)
        d!!
        assertEquals(3, d.rooms.size)
        assertEquals(21.7, d.rooms[0].temperature!!, 0.0)
        assertEquals(true, d.rooms[0].heating)
        assertNull(d.rooms[1].temperature)
        assertNull(d.rooms[1].target)
        assertNull(d.rooms[1].heating)
        assertEquals("Łazienka pod", d.rooms[1].name)
        assertEquals("Room 3", d.rooms[2].name)
        assertEquals(999900L, d.lastUpdate)
    }

    @Test
    fun parseRoomsHandlesBadInput() {
        assertNull(Parse.rooms(null))
        assertNull(Parse.rooms(""))
        assertNull(Parse.rooms("<html>"))
        assertNull(Parse.rooms("""{"now":1}"""))
        val d = Parse.rooms("""{"now":5,"timezone":"Mars/Base","last_update":null,"rooms":[]}""")!!
        assertNull(d.lastUpdate)
        assertEquals("UTC", d.timezone)
    }

    @Test
    fun parsesHistoryKeepingGaps() {
        val h = Parse.history("""{"bucket":300,"t":[1,2,3,4],"temperature":[20.0,null,20.2],"target":[21,21,null,21],"heating":[0,1,null,0.5]}""")!!
        assertEquals(4, h.t.size)
        assertEquals(listOf(20.0, null, 20.2, null), h.temperature)
        assertEquals(listOf(21.0, 21.0, null, 21.0), h.target)
        assertEquals(listOf(0.0, 1.0, null, 0.5), h.heating)
        assertNull(Parse.history("""{"bucket":300}"""))
    }

    @Test
    fun formatsTemperatures() {
        assertEquals("21.7°", Format.temp(21.7))
        assertEquals("21.0°", Format.temp(21.0))
        assertEquals("0.0°", Format.temp(-0.04))
        assertEquals("-3.5°", Format.temp(-3.5))
        assertEquals("–", Format.temp(null))
        assertEquals("→ 21.5°", Format.target(21.5))
        assertEquals("", Format.target(null))
    }

    @Test
    fun clockUsesServerZone() {
        // 2026-01-15 12:30:00 UTC is 13:30 in Warsaw and 12:30 in UTC.
        val t = 1768480200L
        assertEquals("13:30", Format.clock(t, "Europe/Warsaw"))
        assertEquals("12:30", Format.clock(t, "UTC"))
    }

    @Test
    fun staleness() {
        val fresh = RoomsData(1000, "UTC", 900, emptyList())
        assertFalse(Freshness.isStale(fresh, 0, 1000))
        assertTrue(Freshness.isStale(fresh, 0, Freshness.CACHE_STALE_MS + 1))
        assertTrue(Freshness.isStale(RoomsData(1000, "UTC", 600, emptyList()), 0, 0))
        assertTrue(Freshness.isStale(RoomsData(1000, "UTC", null, emptyList()), 0, 0))
    }

    @Test
    fun sparkRangeKeepsAtLeastFourDegrees() {
        val (lo, hi) = WidgetMath.sparkRange(listOf(21.0, null, 21.1), listOf(21.5, null))!!
        assertEquals(4.0, hi - lo, 1e-9)
        assertTrue(lo < 21.0 && hi > 21.5)
        val wide = WidgetMath.sparkRange(listOf(15.0, 25.0), emptyList())!!
        assertEquals(15.0, wide.first, 0.0)
        assertEquals(25.0, wide.second, 0.0)
        assertNull(WidgetMath.sparkRange(listOf(null, null), listOf(21.0)))
    }

    @Test
    fun allLayoutFitsFiveRoomsInFourByTwo() {
        val l = WidgetMath.chooseAll(320f, 120f, 5)
        assertEquals(0, l.more)
        assertEquals(5, l.shown)
        assertTrue(l.header)
    }

    @Test
    fun allLayoutSaysHowManyAreHidden() {
        val l = WidgetMath.chooseAll(160f, 110f, 5)
        assertTrue(l.more > 0)
        assertEquals(5, l.shown + l.more)
        assertTrue(l.rows * l.cols >= l.shown)
    }

    @Test
    fun allLayoutStripReservesACellForMore() {
        val l = WidgetMath.chooseAll(250f, 56f, 5)
        assertFalse(l.header)
        assertEquals(5, l.shown + l.more)
        assertTrue(l.shown < l.rows * l.cols || l.more == 0)
    }
}
