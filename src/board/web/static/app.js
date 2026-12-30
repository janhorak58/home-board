(function () {
  "use strict";

  var STALE_S = 300;
  var REFRESH_MS = 60000;
  var RANGE_SECONDS = { "24h": 86400, "7d": 604800, "30d": 2592000 };
  var MIN_ZOOM_S = 900; // closest zoom: 15 minutes
  var MIN_SPAN_C = 4; // y axis always shows at least 4 degrees, so 0.1 degree steps stay small
  var DASH = "\u2014";

  var state = {
    rooms: null, // null until the first answer
    tz: "UTC",
    lastUpdate: null,
    clockSkew: 0, // server time minus device time, in seconds
    selected: null,
    range: load("board.range"),
    history: null,
    plot: null,
    zoom: null, // {min, max} in unix seconds while zoomed in
  };
  if (!RANGE_SECONDS[state.range]) state.range = "24h";
  var historyCache = {}; // "room|range" -> last answer, shown at once while a new one loads
  var openedFromList = false;
  var wide = window.matchMedia("(min-width: 860px)");

  var $ = function (id) { return document.getElementById(id); };
  var $title = $("title"), $status = $("status"), $warning = $("warning"), $refresh = $("refresh");
  var $rooms = $("rooms"), $detail = $("detail"), $chips = $("chips"), $hero = $("hero");
  var $ranges = $("ranges"), $readout = $("readout"), $chart = $("chart"), $empty = $("empty");
  var $zoom = $("zoom"), $stats = $("stats"), $menu = $("menu");

  function load(key) {
    try { return localStorage.getItem(key); } catch (e) { return null; }
  }
  function save(key, value) {
    try { localStorage.setItem(key, value); } catch (e) { /* private mode */ }
  }

  function fetchJSON(url) {
    return fetch(url, { credentials: "same-origin", cache: "no-store" }).then(function (r) {
      if (r.status === 401) {
        window.location.href = "login";
        throw new Error("unauthorized");
      }
      if (!r.ok) throw new Error("HTTP " + r.status);
      return r.json();
    });
  }

  function el(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text !== undefined) e.textContent = text;
    return e;
  }

  function icon(name) {
    var ns = "http://www.w3.org/2000/svg";
    var svg = document.createElementNS(ns, "svg"), use = document.createElementNS(ns, "use");
    use.setAttribute("href", "#i-" + name);
    svg.setAttribute("aria-hidden", "true");
    svg.appendChild(use);
    return svg;
  }

  function heatingLabel() {
    var e = el("span", "heating");
    e.appendChild(icon("flame"));
    e.appendChild(document.createTextNode("Heating"));
    return e;
  }

  function degrees(v) {
    return v === null || v === undefined ? DASH : v.toFixed(1) + "\u00b0";
  }

  function css(name) {
    return getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  }

  function duration(seconds) {
    var m = Math.round(seconds / 60);
    if (m < 60) return m + " min";
    var h = Math.floor(m / 60);
    if (h < 48) return h + " h" + (m % 60 ? " " + (m % 60) + " min" : "");
    return Math.floor(h / 24) + " d " + (h % 24) + " h";
  }

  function serverNow() { return Date.now() / 1000 + state.clockSkew; }

  var stampFmt = null;
  function stamp(ts) {
    if (!stampFmt || stampFmt.resolvedOptions().timeZone !== state.tz) {
      stampFmt = new Intl.DateTimeFormat("en-GB", {
        timeZone: state.tz, weekday: "short", day: "numeric", month: "short",
        hour: "2-digit", minute: "2-digit", hour12: false,
      });
    }
    return stampFmt.format(new Date(ts * 1000));
  }

  function room(id) {
    return (state.rooms || []).filter(function (r) { return r.id === id; })[0];
  }

  /* ---------- routing: "#room=3" is the room view, no fragment is the list ---------- */

  function hashRoom() {
    var m = /^#room=(\d{1,9})$/.exec(location.hash);
    return m ? Number(m[1]) : null;
  }

  function route() {
    if (!state.rooms) return;
    var id = hashRoom();
    if (id !== null && !room(id)) id = null;
    document.body.dataset.view = id === null ? "list" : "room";
    if (id === null && wide.matches && state.rooms.length) {
      var saved = Number(load("board.room"));
      id = room(saved) ? saved : state.rooms[0].id;
    }
    if (id === null) openedFromList = false;
    var changed = id !== state.selected;
    state.selected = id;
    if (id !== null) save("board.room", String(id));
    render();
    if (changed && id !== null) {
      if (!wide.matches) window.scrollTo(0, 0);
      loadHistory().catch(showOffline);
    }
  }

  function openRoom(id) {
    if (document.body.dataset.view === "list" && !wide.matches) {
      openedFromList = true;
      location.hash = "room=" + id;
    } else {
      location.replace("#room=" + id); // switching rooms must not pile up "back" steps
    }
  }

  $("back").addEventListener("click", function () {
    if (openedFromList) history.back();
    else {
      history.replaceState(null, "", location.pathname + location.search);
      route();
    }
  });
  window.addEventListener("hashchange", route);
  wide.addEventListener("change", route);

  /* ---------- rooms ---------- */

  function renderStatus() {
    if (!state.rooms) return;
    if (state.lastUpdate === null) {
      $status.textContent = "Waiting for the first reading";
      return;
    }
    var age = Math.max(0, serverNow() - state.lastUpdate);
    var on = state.rooms.filter(function (r) { return r.heating === true; }).length;
    var heating = on ? on + " of " + state.rooms.length + " heating" : "Nothing heating";
    var fresh = age < 90 ? "just now" : duration(age) + " ago";
    $status.textContent = state.selected !== null && !wide.matches
      ? "Updated " + fresh
      : heating + " \u00b7 updated " + fresh;
  }

  function warn(text) {
    $warning.hidden = !text;
    $warning.textContent = text || "";
  }

  function showOffline(e) {
    if (e && e.message === "unauthorized") return;
    $detail.classList.remove("loading");
    warn("Can't reach the server. Trying again every minute.");
  }

  function render() {
    var current = room(state.selected);
    $title.textContent = current && !wide.matches ? current.name : "Rooms";
    renderStatus();

    $rooms.textContent = "";
    $chips.textContent = "";
    state.rooms.forEach(function (r) {
      var stale = r.age > STALE_S;
      var b = el("button", "room" + (stale ? " stale" : ""));
      b.type = "button";
      b.setAttribute("aria-current", String(r.id === state.selected));
      var left = el("span");
      left.appendChild(el("span", "name", r.name));
      var sub = el("span", "sub");
      sub.appendChild(el("span", "", "Target " + degrees(r.target)));
      if (r.heating === true) sub.appendChild(heatingLabel());
      if (stale) sub.appendChild(el("span", "", duration(r.age) + " old"));
      left.appendChild(sub);
      b.appendChild(left);
      b.appendChild(el("span", "temp", degrees(r.temperature)));
      b.addEventListener("click", function () { openRoom(r.id); });
      $rooms.appendChild(b);

      var chip = el("button", "", r.name);
      chip.type = "button";
      chip.setAttribute("aria-current", String(r.id === state.selected));
      chip.addEventListener("click", function () { openRoom(r.id); });
      $chips.appendChild(chip);
      if (r.id === state.selected) {
        $chips.scrollLeft = chip.offsetLeft - ($chips.clientWidth - chip.offsetWidth) / 2;
      }
    });
    if (!state.rooms.length) $rooms.appendChild(el("p", "empty", "No rooms yet. They appear after the first reading."));

    $detail.hidden = !current;
    if (!current) return;
    $hero.textContent = "";
    $hero.appendChild(el("span", "temp", degrees(current.temperature)));
    var side = el("span", "side");
    side.appendChild(el("span", "target", "Target " + degrees(current.target)));
    side.appendChild(current.heating === true ? heatingLabel()
      : el("span", "", current.heating === false ? "Not heating" : "Heating state unknown"));
    $hero.appendChild(side);
  }

  function loadRooms() {
    return fetchJSON("api/rooms").then(function (data) {
      state.rooms = data.rooms;
      state.tz = data.timezone;
      state.lastUpdate = data.last_update;
      state.clockSkew = data.now - Date.now() / 1000;
      var age = data.last_update === null ? 0 : data.now - data.last_update;
      warn(age > STALE_S
        ? "The last reading is " + duration(age) + " old. The heating panel or the server may be offline."
        : "");
    });
  }

  /* ---------- history ---------- */

  function renderRanges() {
    Array.prototype.forEach.call($ranges.children, function (b) {
      b.setAttribute("aria-pressed", String(b.dataset.range === state.range));
    });
  }

  function loadHistory() {
    if (state.selected === null) return Promise.resolve();
    var id = state.selected, range = state.range, key = id + "|" + range;
    if (historyCache[key]) {
      if (state.history !== historyCache[key]) showHistory(historyCache[key]);
    } else {
      $detail.classList.add("loading");
    }
    return fetchJSON("api/history?room=" + id + "&range=" + range).then(function (h) {
      historyCache[key] = h;
      if (id === state.selected && range === state.range) showHistory(h);
    });
  }

  function showHistory(h) {
    state.history = h;
    $detail.classList.remove("loading");
    drawChart();
  }

  function destroyPlot() {
    if (state.plot) { state.plot.destroy(); state.plot = null; }
  }

  function drawHeatBands(u) {
    var h = state.history, xs = h.t, bb = u.bbox, ctx = u.ctx, rgb = css("--heat");
    ctx.save();
    ctx.beginPath();
    ctx.rect(bb.left, bb.top, bb.width, bb.height);
    ctx.clip();
    for (var i = 0; i < xs.length; i++) {
      if (!h.heating[i]) continue;
      var x0 = Math.round(u.valToPos(xs[i], "x", true));
      var x1 = Math.round(u.valToPos(xs[i] + h.bucket, "x", true));
      ctx.fillStyle = "rgba(" + rgb + "," + (h.heating[i] * 0.35).toFixed(3) + ")";
      ctx.fillRect(x0, bb.top, Math.max(1, x1 - x0), bb.height);
    }
    ctx.restore();
  }

  function yRange(u, min, max) {
    if (min === null || max === null) return [15, 25];
    if (max - min < MIN_SPAN_C) {
      var mid = (min + max) / 2;
      min = mid - MIN_SPAN_C / 2;
      max = mid + MIN_SPAN_C / 2;
    }
    return [Math.floor(min - 0.2), Math.ceil(max + 0.2)];
  }

  // Values under the finger, or the newest point when nothing is selected.
  function renderReadout(u) {
    var h = state.history, i = u.cursor.idx;
    var latest = i === null || i === undefined;
    if (latest) for (i = h.t.length - 1; i >= 0 && h.temperature[i] === null; i--);
    $readout.textContent = "";
    if (i < 0) return;
    $readout.appendChild(el("div", "when", latest ? (wide.matches ? "Point at" : "Slide along") + " the chart to see past values" : stamp(h.t[i])));
    var values = el("div", "values");
    values.appendChild(el("span", "r-temp", degrees(h.temperature[i])));
    values.appendChild(el("span", "r-target", "Target " + degrees(h.target[i])));
    var heat = h.heating[i];
    if (heat !== null && heat !== undefined) {
      values.appendChild(el("span", "r-heat", heat >= 1 ? "Heating"
        : heat > 0 ? "Heating " + Math.round(heat * 100) + "% of the time" : "Not heating"));
    }
    $readout.appendChild(values);
  }

  // Numbers for the part of the chart that is on screen.
  function renderStats() {
    var h = state.history, z = state.zoom || fullRange();
    var min = Infinity, max = -Infinity, sum = 0, n = 0, heated = 0;
    for (var i = 0; i < h.t.length; i++) {
      if (h.t[i] < z.min || h.t[i] > z.max) continue;
      heated += (h.heating[i] || 0) * h.bucket;
      var v = h.temperature[i];
      if (v === null) continue;
      if (v < min) min = v;
      if (v > max) max = v;
      sum += v;
      n++;
    }
    $stats.textContent = "";
    if (!n) return;
    [["Lowest", degrees(min)], ["Highest", degrees(max)], ["Average", degrees(sum / n)], ["Heating on for", duration(heated)]]
      .forEach(function (s) {
        var d = el("div");
        d.appendChild(el("dt", "", s[0]));
        d.appendChild(el("dd", "", s[1]));
        $stats.appendChild(d);
      });
  }

  /* ---------- zoom ---------- */

  function fullRange() {
    var t = state.history.t;
    return { min: t[0], max: t[t.length - 1] };
  }

  // Clamp to the data, keep at least MIN_ZOOM_S, and treat "everything" as not zoomed.
  function setZoom(z) {
    if (z) {
      var full = fullRange();
      var span = Math.min(Math.max(z.max - z.min, MIN_ZOOM_S), full.max - full.min);
      var min = Math.min(Math.max(z.min, full.min), full.max - span);
      z = span >= full.max - full.min ? null : { min: min, max: min + span };
    }
    state.zoom = z;
    if (state.plot) state.plot.setScale("x", z || fullRange());
    renderZoom();
    renderStats();
  }

  function renderZoom() {
    var z = state.zoom, full = fullRange();
    var off = {
      earlier: !z || z.min <= full.min, later: !z || z.max >= full.max,
      out: !z, all: !z, in: !!z && z.max - z.min <= MIN_ZOOM_S,
    };
    Array.prototype.forEach.call($zoom.children, function (b) { b.disabled = off[b.dataset.zoom]; });
  }

  $zoom.addEventListener("click", function (ev) {
    var b = ev.target.closest("button");
    if (!b || !state.plot) return;
    var z = state.zoom || fullRange(), span = z.max - z.min, how = b.dataset.zoom;
    if (how === "all") return setZoom(null);
    if (how === "earlier") return setZoom({ min: z.min - span / 2, max: z.max - span / 2 });
    if (how === "later") return setZoom({ min: z.min + span / 2, max: z.max + span / 2 });
    // Zoom around the selected point. With none selected, keep the newest data in view.
    var i = state.plot.cursor.idx;
    var at = i === null || i === undefined ? z.max : state.history.t[i];
    var k = how === "in" ? 0.5 : 2;
    var min = at - (at - z.min) * k;
    setZoom({ min: min, max: min + span * k });
  });

  // One finger: move the cursor to read values. Two fingers: pinch to zoom, move to pan.
  function attachTouch(u) {
    var over = u.over, pinch = null;
    function px(t) { return t.clientX - over.getBoundingClientRect().left; }
    function onTouch(ev) {
      var ts = ev.touches;
      if (ts.length === 1) {
        pinch = null;
        var rect = over.getBoundingClientRect();
        u.setCursor({ left: ts[0].clientX - rect.left, top: ts[0].clientY - rect.top });
      } else if (ts.length === 2) {
        ev.preventDefault();
        var p0 = px(ts[0]), p1 = px(ts[1]);
        if (!pinch || ev.type === "touchstart") {
          pinch = { v0: u.posToVal(p0, "x"), v1: u.posToVal(p1, "x") };
          return;
        }
        if (Math.abs(p1 - p0) < 10) return;
        // Keep the times first touched under each finger: solve the linear map.
        var secPerPx = (pinch.v1 - pinch.v0) / (p1 - p0);
        var min = pinch.v0 - p0 * secPerPx;
        setZoom({ min: min, max: min + over.clientWidth * secPerPx });
      }
    }
    over.addEventListener("touchstart", onTouch, { passive: false });
    over.addEventListener("touchmove", onTouch, { passive: false });
    over.addEventListener("touchend", function (ev) { if (ev.touches.length < 2) pinch = null; });
  }

  /* ---------- chart ---------- */

  function chartSize() {
    return {
      width: $chart.clientWidth || 320,
      height: wide.matches ? 380 : Math.min(340, Math.max(220, Math.round(window.innerHeight * 0.36))),
    };
  }

  function drawChart() {
    var h = state.history;
    var hasData = h.temperature.some(function (v) { return v !== null; });
    $empty.hidden = hasData;
    $chart.hidden = $zoom.hidden = $readout.hidden = !hasData;
    if (!hasData) {
      destroyPlot();
      $stats.textContent = "";
      return;
    }
    var data = [h.t, h.temperature, h.target];

    // Same range already on screen: swap the data and keep zoom and cursor.
    if (state.plot && state.plot.board === h.range) {
      state.plot.batch(function (u) {
        u.setData(data);
        if (state.zoom) u.setScale("x", state.zoom);
      });
      renderReadout(state.plot);
      renderZoom();
      renderStats();
      return;
    }
    destroyPlot();

    var tz = state.tz, size = chartSize();
    var axis = { stroke: css("--muted"), grid: { stroke: css("--grid") }, ticks: { show: false } };
    var u = new uPlot({
      width: size.width,
      height: size.height,
      padding: [8, 18, 0, 0],
      tzDate: function (ts) { return uPlot.tzDate(new Date(ts * 1000), tz); },
      scales: { x: { time: true }, y: { range: yRange } },
      // Drag selects a time span, setSelect below turns it into a zoom.
      cursor: { y: false, drag: { x: true, y: false, setScale: false } },
      legend: { show: false },
      axes: [
        Object.assign({}, axis, {
          // 24-hour clock, day.month dates: [min tick incr, default, year, month, day, hour, min, sec, mode]
          values: [
            [86400 * 28, "{MMM}", "\n{YYYY}", null, null, null, null, null, 1],
            [86400, "{D}.{M}.", "\n{YYYY}", null, null, null, null, null, 1],
            [60, "{HH}:{mm}", "\n{D}.{M}.{YYYY}", null, "\n{D}.{M}.", null, null, null, 1],
          ],
        }),
        Object.assign({}, axis, {
          size: 40,
          values: function (u, vals) { return vals.map(function (v) { return v + "\u00b0"; }); },
        }),
      ],
      series: [
        {},
        { stroke: css("--line-temp"), width: 2.5, spanGaps: false, paths: uPlot.paths.spline(), points: { show: false } },
        { stroke: css("--line-target"), width: 2, dash: [6, 4], spanGaps: false, paths: uPlot.paths.stepped({ align: 1 }), points: { show: false } },
      ],
      hooks: {
        drawClear: [drawHeatBands],
        setCursor: [renderReadout],
        setSelect: [function (u) {
          if (u.select.width < 5) return;
          var min = u.posToVal(u.select.left, "x"), max = u.posToVal(u.select.left + u.select.width, "x");
          u.setSelect({ left: 0, width: 0, top: 0, height: 0 }, false);
          setZoom({ min: min, max: max });
        }],
      },
    }, data, $chart);
    u.board = h.range;
    u.over.addEventListener("dblclick", function () { setZoom(null); });
    attachTouch(u);
    state.plot = u;
    if (state.zoom) u.setScale("x", state.zoom);
    renderReadout(u);
    renderZoom();
    renderStats();
  }

  new ResizeObserver(function () {
    if (!state.plot || !$chart.clientWidth) return;
    var size = chartSize();
    if (size.width !== state.plot.width) state.plot.setSize(size);
  }).observe($chart);

  $ranges.addEventListener("click", function (ev) {
    var b = ev.target.closest("button");
    if (!b || b.dataset.range === state.range) return;
    state.range = b.dataset.range;
    save("board.range", state.range);
    state.zoom = null;
    renderRanges();
    loadHistory().catch(showOffline);
  });

  /* ---------- refresh ---------- */

  function refresh() {
    $refresh.classList.add("busy");
    return loadRooms().then(function () {
      var before = state.selected;
      route(); // loads the history itself when the selection changes
      if (before === state.selected) return loadHistory();
    }).catch(showOffline).then(function () { $refresh.classList.remove("busy"); });
  }

  $refresh.addEventListener("click", refresh);
  document.addEventListener("click", function (ev) {
    if ($menu.open && !$menu.contains(ev.target)) $menu.open = false;
  });
  document.addEventListener("visibilitychange", function () {
    if (!document.hidden) refresh();
  });
  window.matchMedia("(prefers-color-scheme: dark)").addEventListener("change", function () {
    destroyPlot();
    if (state.history) drawChart();
  });

  $("app-settings").hidden = !/ HomeBoardApp\//.test(navigator.userAgent);
  renderRanges();
  refresh();
  setInterval(function () { if (!document.hidden) refresh(); }, REFRESH_MS);
  setInterval(renderStatus, 10000);
})();
