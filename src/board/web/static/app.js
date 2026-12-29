(function () {
  "use strict";

  var STALE_S = 300;
  var REFRESH_MS = 60000;
  var RANGE_SECONDS = { "24h": 86400, "7d": 604800, "30d": 2592000 };
  var MIN_ZOOM_S = 900; // closest zoom: 15 minutes
  var MIN_SPAN_C = 4; // y axis always shows at least 4 degrees, so 0.1 degree steps stay small

  var state = {
    rooms: [],
    tz: "UTC",
    selected: load("board.room"),
    range: load("board.range") || "24h",
    history: null,
    plot: null,
    zoom: null, // {min, max} in unix seconds while zoomed in
  };
  if (!RANGE_SECONDS[state.range]) state.range = "24h";

  var $cards = document.getElementById("cards");
  var $updated = document.getElementById("updated");
  var $warning = document.getElementById("warning");
  var $chart = document.getElementById("chart");
  var $title = document.getElementById("chart-title");
  var $note = document.getElementById("chart-note");
  var $ranges = document.getElementById("ranges");
  var $readout = document.getElementById("readout");
  var $reset = document.getElementById("reset-zoom");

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

  function fmt(v, digits) {
    return v === null || v === undefined ? "\u2014" : v.toFixed(digits);
  }

  function clock(ts, tz) {
    return new Intl.DateTimeFormat("en-GB", {
      timeZone: tz, hour: "2-digit", minute: "2-digit", hour12: false,
    }).format(new Date(ts * 1000));
  }

  var stampFmt = null;
  function stamp(ts) {
    if (!stampFmt || stampFmt.resolvedOptions().timeZone !== state.tz) {
      stampFmt = new Intl.DateTimeFormat("en-GB", {
        timeZone: state.tz, weekday: "short", day: "numeric", month: "numeric",
        hour: "2-digit", minute: "2-digit", hour12: false,
      });
    }
    return stampFmt.format(new Date(ts * 1000));
  }

  function el(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text !== undefined) e.textContent = text;
    return e;
  }

  function renderHeader(data) {
    if (data.last_update === null) {
      $updated.textContent = "Last updated \u2014";
      $warning.hidden = false;
      $warning.textContent = "No data yet.";
      return;
    }
    $updated.textContent = "Last updated " + clock(data.last_update, data.timezone);
    var ageMin = Math.floor((data.now - data.last_update) / 60);
    if (data.now - data.last_update > STALE_S) {
      $warning.hidden = false;
      $warning.textContent =
        "Data is " + ageMin + " min old. The collector or the panel may be offline.";
    } else {
      $warning.hidden = true;
    }
  }

  function renderCards() {
    $cards.textContent = "";
    state.rooms.forEach(function (room) {
      var card = el("button", "card");
      card.type = "button";
      var stale = room.age > STALE_S;
      if (stale) card.classList.add("stale");
      card.setAttribute("aria-pressed", String(room.id === state.selected));
      card.appendChild(el("span", "name", room.name));
      card.appendChild(el("span", "temp", fmt(room.temperature, 1) + (room.temperature === null ? "" : "\u00b0")));
      card.appendChild(el("span", "target", "Target " + fmt(room.target, 1) + (room.target === null ? "" : "\u00b0")));
      var label = room.heating === true ? "Heating" : room.heating === false ? "Off" : "Unknown";
      card.appendChild(el("span", "badge" + (room.heating === true ? " on" : ""), label));
      if (stale) {
        card.appendChild(el("span", "stale-note", "Reading is " + Math.floor(room.age / 60) + " min old"));
      }
      card.addEventListener("click", function () {
        state.selected = room.id;
        save("board.room", String(room.id));
        renderCards();
        loadHistory();
      });
      $cards.appendChild(card);
    });
  }

  function renderRanges() {
    Array.prototype.forEach.call($ranges.querySelectorAll("button"), function (b) {
      b.setAttribute("aria-pressed", String(b.dataset.range === state.range));
    });
  }

  function loadRooms() {
    return fetchJSON("api/rooms").then(function (data) {
      state.rooms = data.rooms;
      state.tz = data.timezone;
      renderHeader(data);
      var ids = data.rooms.map(function (r) { return String(r.id); });
      if (state.selected === null || ids.indexOf(String(state.selected)) < 0) {
        state.selected = data.rooms.length ? data.rooms[0].id : null;
      } else {
        state.selected = Number(state.selected);
      }
      renderCards();
    });
  }

  function loadHistory() {
    if (state.selected === null) {
      destroyPlot();
      $title.textContent = "";
      $note.textContent = "";
      return Promise.resolve();
    }
    var room = state.selected, range = state.range;
    return fetchJSON("api/history?room=" + encodeURIComponent(room) + "&range=" + encodeURIComponent(range))
      .then(function (h) {
        if (room !== state.selected || range !== state.range) return; // stale response
        state.history = h;
        drawChart();
      });
  }

  function destroyPlot() {
    if (state.plot) { state.plot.destroy(); state.plot = null; }
  }

  function css(name) {
    return getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  }

  function heatBands(getHeating, getBucket) {
    return {
      hooks: {
        drawClear: [function (u) {
          var heating = getHeating(), bucket = getBucket();
          var xs = u.data[0];
          var ctx = u.ctx, bb = u.bbox, rgb = css("--heat");
          ctx.save();
          ctx.beginPath();
          ctx.rect(bb.left, bb.top, bb.width, bb.height);
          ctx.clip();
          for (var i = 0; i < xs.length; i++) {
            var share = heating[i];
            if (share === null || share === undefined || share <= 0) continue;
            var x0 = Math.round(u.valToPos(xs[i], "x", true));
            var x1 = Math.round(u.valToPos(xs[i] + bucket, "x", true));
            ctx.fillStyle = "rgba(" + rgb + "," + (share * 0.35).toFixed(3) + ")";
            ctx.fillRect(x0, bb.top, Math.max(1, x1 - x0), bb.height);
          }
          ctx.restore();
        }],
      },
    };
  }

  function degrees(v) {
    return v === null || v === undefined ? "\u2014" : v.toFixed(1) + "\u00b0";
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

  // Values under the cursor, or the newest point when nothing is selected.
  function renderReadout(u) {
    var h = state.history;
    var i = u.cursor.idx;
    var latest = i === null || i === undefined;
    if (latest) {
      for (i = h.temperature.length - 1; i >= 0 && h.temperature[i] === null; i--);
      if (i < 0) { $readout.textContent = ""; return; }
    }
    var heat = h.heating[i];
    var parts = [
      ["r-time", (latest ? "Latest, " : "") + stamp(h.t[i])],
      ["r-temp", degrees(h.temperature[i])],
      ["r-target", "Target " + degrees(h.target[i])],
      ["r-heat", heat === null || heat === undefined ? "" : heat > 0 ? "Heating " + Math.round(heat * 100) + "%" : "Not heating"],
    ];
    $readout.textContent = "";
    parts.forEach(function (p) { if (p[1]) $readout.appendChild(el("span", p[0], p[1])); });
  }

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
    $reset.hidden = !z;
    if (state.plot) state.plot.setScale("x", z || fullRange());
  }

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

  function chartData(h) {
    return [h.t, h.temperature, h.target];
  }

  function drawChart() {
    var h = state.history;
    if (!h) return;
    var room = state.rooms.filter(function (r) { return r.id === h.room; })[0];
    $title.textContent = (room ? room.name : h.name) + ", " + h.range;
    var hasData = h.temperature.some(function (v) { return v !== null; });
    $note.textContent = hasData
      ? "Shaded: share of time the room was heating. Phone: slide a finger to read values, pinch with two fingers to zoom. Computer: drag across the chart to zoom, double-click to reset."
      : "No data in this range.";

    // Same range already on screen: swap the data and keep zoom and cursor.
    if (state.plot && state.plot.board === h.range) {
      state.plot.batch(function (u) {
        u.setData(chartData(h));
        if (state.zoom) u.setScale("x", state.zoom);
      });
      renderReadout(state.plot);
      return;
    }
    destroyPlot();

    var tz = state.tz;
    var fg = css("--muted"), grid = css("--grid");
    var width = $chart.clientWidth || 320;
    var small = width < 480;
    var opts = {
      width: width,
      height: small ? 280 : 360,
      tzDate: function (ts) { return uPlot.tzDate(new Date(ts * 1000), tz); },
      scales: { x: { time: true }, y: { range: yRange } },
      // Drag selects a time span, setSelect below turns it into a zoom.
      cursor: { y: false, drag: { x: true, y: false, setScale: false } },
      legend: { show: false },
      axes: [
        {
          stroke: fg, grid: { stroke: grid }, ticks: { stroke: grid },
          // 24-hour clock, day.month dates: [min tick incr, default, year, month, day, hour, min, sec, mode]
          values: [
            [86400 * 28, "{MMM}", "\n{YYYY}", null, null, null, null, null, 1],
            [86400, "{D}.{M}.", "\n{YYYY}", null, null, null, null, null, 1],
            [60, "{HH}:{mm}", "\n{D}.{M}.{YYYY}", null, "\n{D}.{M}.", null, null, null, 1],
          ],
        },
        {
          stroke: fg, grid: { stroke: grid }, ticks: { stroke: grid },
          size: small ? 44 : 52,
          values: function (u, vals) { return vals.map(function (v) { return v + "\u00b0"; }); },
        },
      ],
      series: [
        { value: "{D}.{M}. {HH}:{mm}" },
        {
          label: "Temp", stroke: css("--line-temp"), width: 2, spanGaps: false,
          paths: uPlot.paths.spline(),
        },
        {
          label: "Target", stroke: css("--line-target"), width: 2, dash: [6, 4], spanGaps: false,
          paths: uPlot.paths.stepped({ align: 1 }),
        },
      ],
      hooks: {
        drawClear: heatBands(function () { return state.history.heating; }, function () { return state.history.bucket; }).hooks.drawClear,
        setCursor: [renderReadout],
        setSelect: [function (u) {
          if (u.select.width < 5) return;
          var min = u.posToVal(u.select.left, "x"), max = u.posToVal(u.select.left + u.select.width, "x");
          u.setSelect({ left: 0, width: 0, top: 0, height: 0 }, false);
          setZoom({ min: min, max: max });
        }],
      },
    };
    var u = new uPlot(opts, chartData(h), $chart);
    u.board = h.range;
    u.over.addEventListener("dblclick", function () { setZoom(null); });
    attachTouch(u);
    state.plot = u;
    if (state.zoom) u.setScale("x", state.zoom);
    renderReadout(u);
  }

  var resizeObserver = new ResizeObserver(function () {
    if (state.plot) {
      var w = $chart.clientWidth;
      if (w && w !== state.plot.width) state.plot.setSize({ width: w, height: w < 480 ? 280 : 360 });
    }
  });
  resizeObserver.observe($chart);

  $ranges.addEventListener("click", function (ev) {
    var b = ev.target.closest("button");
    if (!b || !RANGE_SECONDS[b.dataset.range]) return;
    state.range = b.dataset.range;
    save("board.range", state.range);
    state.zoom = null;
    $reset.hidden = true;
    renderRanges();
    loadHistory();
  });

  $reset.addEventListener("click", function () { setZoom(null); });

  function refresh() {
    return loadRooms().then(loadHistory).catch(function (e) {
      if (e.message !== "unauthorized") {
        $warning.hidden = false;
        $warning.textContent = "Cannot reach the server. Retrying\u2026";
      }
    });
  }

  if (window.matchMedia) {
    window.matchMedia("(prefers-color-scheme: dark)").addEventListener("change", function () {
      destroyPlot();
      drawChart();
    });
  }
  document.addEventListener("visibilitychange", function () {
    if (document.visibilityState === "visible") refresh();
  });

  renderRanges();
  refresh();
  setInterval(refresh, REFRESH_MS);
})();
