"use strict";
// Mōtus web dashboard. Plain JS, no build step. Data is stored metric; display units are a toggle.

const $ = (s, el = document) => el.querySelector(s);
const view = $("#view");
const state = {
  token: localStorage.getItem("motus.token"),
  me: null,
  vehicles: [],
  vehicleId: +localStorage.getItem("motus.vehicle") || null,
  us: localStorage.getItem("motus.units") !== "metric",
  ws: null,
  cleanup: [],
};

// ---------- helpers ----------
function esc(s) { return String(s ?? "").replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c])); }
function h(html) { const t = document.createElement("template"); t.innerHTML = html.trim(); return t.content.firstElementChild; }
function uuid() { return crypto.randomUUID ? crypto.randomUUID() : ([1e7] + -1e3 + -4e3 + -8e3 + -1e11).replace(/[018]/g, c => (c ^ crypto.getRandomValues(new Uint8Array(1))[0] & 15 >> c / 4).toString(16)); }
const fmtDate = t => new Date(t).toLocaleString([], { dateStyle: "medium", timeStyle: "short" });
const fmtDay = t => new Date(t).toLocaleDateString([], { dateStyle: "medium" });
function fmtDur(s) { if (s == null) return "–"; s = Math.round(s); const hh = Math.floor(s / 3600), mm = Math.floor(s % 3600 / 60); return hh ? `${hh}h ${mm}m` : `${mm}m ${s % 60}s`; }
function num(v, d = 1) { return v == null || isNaN(v) ? "–" : (+v).toFixed(d); }

async function api(path, opts = {}) {
  const res = await fetch(path, {
    ...opts,
    headers: { "Content-Type": "application/json", ...(state.token ? { Authorization: "Bearer " + state.token } : {}), ...(opts.headers || {}) },
    body: opts.body && typeof opts.body !== "string" ? JSON.stringify(opts.body) : opts.body,
  });
  if (res.status === 401 && path !== "/api/auth/login") { logout(); throw new Error("Please log in again"); }
  const body = res.headers.get("content-type")?.includes("json") ? await res.json() : await res.text();
  if (!res.ok) throw new Error(body?.error || res.statusText);
  return body;
}

// ---------- units ----------
const META = {
  speed: ["Speed", "km/h"], rpm: ["RPM", "rpm"], coolant: ["Coolant", "°C"], batt: ["Battery", "V"], load: ["Load", "%"],
  throttle: ["Throttle", "%"], stft1: ["Short trim B1", "%"], ltft1: ["Long trim B1", "%"], stft2: ["Short trim B2", "%"],
  ltft2: ["Long trim B2", "%"], maf: ["MAF", "g/s"], map: ["Intake pressure", "kPa"], iat: ["Intake air", "°C"],
  timing: ["Timing", "°"], o2s1: ["O2 front", "V"], o2s2: ["O2 rear", "V"], lambda1: ["Wideband λ", "λ"], fuel: ["Fuel level", "%"],
  ambient: ["Ambient", "°C"], oilTemp: ["Oil temp", "°C"], ecuV: ["ECU voltage", "V"], catTemp: ["Catalyst temp", "°C"],
  absLoad: ["Absolute load", "%"], cmdLambda: ["Commanded λ", "λ"], pedal: ["Pedal", "%"], fuelRate: ["Fuel rate", "L/h"],
  baro: ["Barometric", "kPa"], odometer: ["Odometer", "km"], runtime: ["Run time", "s"], distClr: ["Since codes cleared", "km"], distMil: ["With MIL on", "km"],
};
function conv(unit, v) {
  if (v == null || isNaN(v)) return [v, unit];
  if (!state.us) return [v, unit];
  switch (unit) {
    case "km/h": return [v * 0.621371, "mph"];
    case "°C": return [v * 9 / 5 + 32, "°F"];
    case "km": return [v * 0.621371, "mi"];
    case "L/h": return [v * 0.264172, "gal/h"];
    default: return [v, unit];
  }
}
const label = k => META[k]?.[0] || k;
const unitOf = k => conv(META[k]?.[1] || "", 0)[1];
const cv = (k, v) => conv(META[k]?.[1] || "", v)[0];
const tempC = v => conv("°C", v); const distK = v => conv("km", v);
function econ(lPer100) { if (lPer100 == null) return ["–", state.us ? "mpg" : "L/100km"]; return state.us ? [num(235.215 / lPer100, 1), "mpg"] : [num(lPer100, 1), "L/100km"]; }

// ---------- charts ----------
const PALETTE = ["#3ba7ff", "#ffb347", "#3fb950", "#d2a8ff", "#ff7b72", "#56d4dd", "#e3b341"];
function chart(el, { title, series, data, height = 220, xTime = true, points = false, scales, bands, markers = [] }) {
  const axis = { stroke: "#8b98a8", grid: { stroke: "#232c38", width: 1 }, ticks: { stroke: "#283241" } };
  const opts = {
    title, width: el.clientWidth || 600, height,
    scales: { x: { time: xTime }, ...(scales || {}) },
    axes: [{ ...axis }, { ...axis, size: 55 }, ...(series.some(s => s.scale === "r") ? [{ ...axis, scale: "r", side: 1, grid: { show: false }, size: 55 }] : [])],
    series: [{}, ...series.map((s, i) => ({
      stroke: s.color || PALETTE[i % PALETTE.length], width: 1.6, spanGaps: s.spanGaps ?? true, scale: s.scale || "y",
      label: s.label, value: (u, v) => v == null ? "–" : (+v).toFixed(s.dec ?? 1),
      points: { show: points, size: 5 }, ...(s.dash ? { dash: [4, 4] } : {}), ...(typeof s.paths === "function" ? { paths: s.paths, fill: (s.color || PALETTE[i % PALETTE.length]) + "99" } : {}),
    }))],
    cursor: { drag: { x: true, y: false } },
    hooks: {
      draw: [u => {
        const ctx = u.ctx;
        for (const m of markers) {
          const x = u.valToPos(m.t / 1000, "x", true);
          if (x < u.bbox.left || x > u.bbox.left + u.bbox.width) continue;
          ctx.save(); ctx.strokeStyle = m.color || "#ffb34788"; ctx.setLineDash([3, 3]); ctx.lineWidth = 1;
          ctx.beginPath(); ctx.moveTo(x, u.bbox.top); ctx.lineTo(x, u.bbox.top + u.bbox.height); ctx.stroke();
          ctx.fillStyle = "#ffb347"; ctx.font = `${11 * devicePixelRatio}px system-ui`; ctx.fillText(m.label.slice(0, 32), x + 4, u.bbox.top + 12 * devicePixelRatio);
          ctx.restore();
        }
      }],
    },
  };
  if (bands) opts.bands = bands;
  const u = new uPlot(opts, data, el);
  const ro = new ResizeObserver(() => u.setSize({ width: el.clientWidth, height }));
  ro.observe(el);
  state.cleanup.push(() => { ro.disconnect(); u.destroy(); });
  return u;
}

/** Merge per-key [[tMs, v], ...] series onto one shared, sorted x axis in seconds. */
function align(keyed, keys) {
  const ts = new Set();
  for (const k of keys) for (const p of keyed[k] || []) ts.add(Math.round(p[0] / 1000));
  const xs = [...ts].sort((a, b) => a - b);
  const idx = new Map(xs.map((t, i) => [t, i]));
  const out = [xs];
  for (const k of keys) {
    const col = new Array(xs.length).fill(null);
    for (const p of keyed[k] || []) col[idx.get(Math.round(p[0] / 1000))] = cv(k, p[1]);
    out.push(col);
  }
  return out;
}

function map(el, track) {
  const m = L.map(el, { zoomControl: true, attributionControl: true });
  L.tileLayer("https://tile.openstreetmap.org/{z}/{x}/{y}.png", { maxZoom: 19, attribution: "© OpenStreetMap contributors" }).addTo(m);
  const line = L.polyline(track.map(g => [g.lat, g.lon]), { color: "#3ba7ff", weight: 4 }).addTo(m);
  if (track.length) m.fitBounds(line.getBounds(), { padding: [20, 20], maxZoom: 16 }); else m.setView([39.5, -98.35], 4);
  state.cleanup.push(() => m.remove());
  return { m, line };
}

// ---------- shell ----------
function logout() {
  if (state.token) fetch("/api/auth/logout", { method: "POST", headers: { Authorization: "Bearer " + state.token } }).catch(() => {});
  localStorage.removeItem("motus.token"); state.token = null; state.me = null;
  location.hash = "#/login";
}

function vehicleSelect() {
  const sel = $("#vehicle");
  sel.innerHTML = state.vehicles.map(v => `<option value="${v.id}">${esc(v.name)}</option>`).join("") || `<option value="">No vehicles</option>`;
  if (!state.vehicles.some(v => v.id === state.vehicleId)) state.vehicleId = state.vehicles[0]?.id || null;
  sel.value = state.vehicleId || "";
}

async function loadVehicles() { state.vehicles = await api("/api/vehicles"); vehicleSelect(); }

$("#vehicle").onchange = e => { state.vehicleId = +e.target.value; localStorage.setItem("motus.vehicle", state.vehicleId); route(); };
$("#units").onclick = () => { state.us = !state.us; localStorage.setItem("motus.units", state.us ? "us" : "metric"); unitsLabel(); route(); };
function unitsLabel() { $("#units").textContent = state.us ? "US units" : "Metric"; }
unitsLabel();

const routes = { login, live, trips, trip, trends, insights, log, garage, account };

async function route() {
  state.cleanup.forEach(f => { try { f(); } catch {} }); state.cleanup = [];
  if (state.ws) { state.ws.onclose = null; state.ws.close(); state.ws = null; }
  const [name, arg] = location.hash.replace(/^#\//, "").split("/");
  if (!state.token && name !== "login") { location.hash = "#/login"; return; }
  if (state.token && !state.me) {
    try { state.me = await api("/api/me"); await loadVehicles(); } catch (e) { return; }
  }
  $("#top").hidden = !state.token;
  document.querySelectorAll("[data-nav]").forEach(a => a.classList.toggle("on", a.dataset.nav === name || (name === "trip" && a.dataset.nav === "trips")));
  view.innerHTML = "";
  try { await (routes[name] || live)(arg); }
  catch (e) { view.append(h(`<div class="panel err">${esc(e.message)}</div>`)); }
}
addEventListener("hashchange", route);

function needVehicle() {
  if (state.vehicleId) return false;
  view.append(h(`<div class="empty">No vehicles yet. <a href="#/garage">Add one in the garage</a>, or start a drive in the app.</div>`));
  return true;
}

// ---------- login ----------
async function login() {
  $("#top").hidden = true;
  view.append(h(`<div class="login panel">
    <h1>Mōtus</h1>
    <form><label>Username<input name="u" autocomplete="username" required></label>
    <label>Password<input name="p" type="password" autocomplete="current-password" required></label>
    <button>Log in</button><div class="err"></div></form></div>`));
  const f = $("form", view);
  f.onsubmit = async e => {
    e.preventDefault();
    try {
      const r = await api("/api/auth/login", { method: "POST", body: { username: f.u.value, password: f.p.value, deviceName: "Web: " + navigator.userAgent.slice(0, 60) } });
      state.token = r.token; state.me = r.user; localStorage.setItem("motus.token", r.token);
      await loadVehicles(); location.hash = "#/live";
    } catch (err) { $(".err", f).textContent = err.message; }
  };
}

// ---------- live ----------
const LIVE_TILES = ["speed", "rpm", "coolant", "batt", "load", "throttle", "stft1", "ltft1", "maf", "iat", "timing", "o2s1", "o2s2", "lambda1", "fuel", "ambient", "oilTemp"];
function tileClass(k, v) {
  if (v == null) return "";
  if (k === "batt") return v < 11.8 ? "bad" : v < 12.3 ? "warn" : v > 13.2 ? "good" : "";
  if (k === "coolant") return v > 108 ? "bad" : v > 102 ? "warn" : "";
  if (k === "stft1" || k === "ltft1") return Math.abs(v) > 15 ? "bad" : Math.abs(v) > 8 ? "warn" : "";
  return "";
}

async function live() {
  view.append(h(`<h1>Live</h1>`));
  const box = h(`<div></div>`); view.append(box);
  const cards = new Map();

  async function refresh() {
    const list = await api("/api/live");
    box.innerHTML = ""; cards.clear();
    if (!list.length) {
      box.append(h(`<div class="empty">Nobody is driving right now. Live data appears here as soon as the app starts a drive.</div>`));
      return;
    }
    for (const lt of list) cards.set(lt.trip.id, liveCard(box, lt));
  }

  await refresh();
  const proto = location.protocol === "https:" ? "wss" : "ws";
  const connect = () => {
    const ws = new WebSocket(`${proto}://${location.host}/api/live/ws?token=${encodeURIComponent(state.token)}`);
    state.ws = ws;
    ws.onmessage = ev => {
      const m = JSON.parse(ev.data);
      if (m.type === "trip_start" || (m.type === "data" && !cards.has(m.tripId))) { refresh(); return; }
      const c = cards.get(m.tripId); if (!c) return;
      if (m.type === "trip_end") c.ended(); else c.push(m);
    };
    ws.onclose = () => { if (state.ws === ws) setTimeout(connect, 3000); };
  };
  connect();
}

function liveCard(box, lt) {
  const v = state.vehicles.find(x => x.id === lt.trip.vehicleId);
  const el = h(`<div class="panel">
    <div class="row" style="justify-content:space-between"><h2 style="margin:0">${esc(v?.name || "Vehicle")} <span class="badge live">live</span></h2>
    <span class="muted small">${esc(lt.trip.driver)} · started ${fmtDate(lt.trip.startedAt)} · <a href="#/trip/${esc(lt.trip.id)}">trip page</a></span></div>
    <div class="tiles" style="margin-top:12px"></div>
    <div class="grid" style="margin-top:12px"><div><h3>Speed & RPM (last 5 min)</h3><div class="chart c1"></div></div>
    <div><h3>Fuel trims</h3><div class="chart c2"></div></div></div>
    <div class="map" style="margin-top:12px"></div></div>`);
  box.append(el);
  const latest = Object.fromEntries(lt.latest.map(s => [s.k, s.v]));
  const tiles = $(".tiles", el);
  function drawTiles() {
    tiles.innerHTML = LIVE_TILES.filter(k => latest[k] != null).map(k => {
      const [val, unit] = conv(META[k][1], latest[k]);
      const dec = ["rpm", "speed", "coolant", "iat", "ambient", "oilTemp", "load", "throttle", "fuel"].includes(k) ? 0 : (k.startsWith("o2") || k === "lambda1") ? 2 : 1;
      return `<div class="tile ${tileClass(k, latest[k])}"><div class="k">${esc(label(k))}</div><div class="v">${num(val, dec)}<span class="u">${esc(unit)}</span></div></div>`;
    }).join("");
  }
  drawTiles();
  const buf = { speed: [], rpm: [], stft1: [], ltft1: [] };
  const sp = unitOf("speed");
  const c1 = chart($(".c1", el), { series: [{ label: `Speed (${sp})`, dec: 0 }, { label: "RPM", scale: "r", dec: 0 }], data: [[], [], []] });
  const c2 = chart($(".c2", el), { series: [{ label: "Short %" }, { label: "Long %" }], data: [[], [], []] });
  const mp = map($(".map", el), lt.gps ? [lt.gps] : []);
  const marker = lt.gps ? L.circleMarker([lt.gps.lat, lt.gps.lon], { radius: 7, color: "#ffb347" }).addTo(mp.m) : null;
  let mk = marker;
  const redraw = () => {
    const cutoff = Date.now() - 5 * 60_000;
    for (const k in buf) buf[k] = buf[k].filter(p => p[0] >= cutoff);
    c1.setData(align(buf, ["speed", "rpm"])); c2.setData(align(buf, ["stft1", "ltft1"]));
  };
  return {
    push(m) {
      for (const s of m.samples) { latest[s.k] = s.v; if (buf[s.k]) buf[s.k].push([s.t, s.v]); }
      for (const g of m.gps) {
        mp.line.addLatLng([g.lat, g.lon]);
        if (!mk) mk = L.circleMarker([g.lat, g.lon], { radius: 7, color: "#ffb347" }).addTo(mp.m); else mk.setLatLng([g.lat, g.lon]);
        mp.m.panTo([g.lat, g.lon], { animate: true });
      }
      if (m.gps.length && mp.line.getLatLngs().length === 1) mp.m.setView(mp.line.getLatLngs()[0], 15);
      drawTiles(); redraw();
    },
    ended() { $(".badge", el).className = "badge"; $(".badge", el).textContent = "ended"; },
  };
}

// ---------- trips ----------
async function trips() {
  if (needVehicle()) return;
  const v = state.vehicles.find(x => x.id === state.vehicleId);
  view.append(h(`<h1>Trips · ${esc(v.name)}</h1>`));
  const list = await api(`/api/vehicles/${v.id}/trips?limit=500`);
  if (!list.length) { view.append(h(`<div class="empty">No trips yet for this vehicle.</div>`)); return; }
  const rows = list.map(t => {
    const s = t.summary || {};
    const [d, du] = distK(s.distanceKm); const [e, eu] = econ(s.lPer100km);
    const status = !t.endedAt ? `<span class="badge live">live</span>` : !t.summary ? `<span class="badge">processing</span>` : "";
    return `<tr class="click" data-id="${esc(t.id)}"><td>${fmtDate(t.startedAt)} ${status}</td><td>${esc(t.driver)}</td>
      <td>${fmtDur(s.durationS)}</td><td>${num(d, 1)} ${du}</td><td>${e} ${eu}</td><td>${num(s.restV, 2)} V</td>
      <td>${num(s.crankMinV, 2)} V</td><td>${s.idleFrac == null ? "–" : Math.round(s.idleFrac * 100) + "%"}</td></tr>`;
  }).join("");
  const el = h(`<div class="panel scroll"><table><thead><tr><th>Start</th><th>Driver</th><th>Duration</th><th>Distance</th>
    <th>Economy (est.)</th><th>Resting V</th><th>Cranking V</th><th>Idle</th></tr></thead><tbody>${rows}</tbody></table></div>`);
  el.onclick = e => { const tr = e.target.closest("tr[data-id]"); if (tr) location.hash = "#/trip/" + tr.dataset.id; };
  view.append(el);
}

const TRIP_CHARTS = [
  { title: "Speed & RPM", keys: ["speed", "rpm"], right: ["rpm"] },
  { title: "Fuel trims", keys: ["stft1", "ltft1", "stft2", "ltft2"] },
  { title: "Oxygen sensors", keys: ["o2s1", "o2s2", "lambda1"], dec: 2 },
  { title: "Temperatures", keys: ["coolant", "iat", "oilTemp", "ambient"] },
  { title: "Battery", keys: ["batt", "ecuV"], dec: 2 },
  { title: "Load, throttle & airflow", keys: ["load", "throttle", "maf", "pedal"] },
  { title: "Ignition timing", keys: ["timing"] },
];

async function trip(id) {
  const [t, samples, gps] = await Promise.all([api(`/api/trips/${id}`), api(`/api/trips/${id}/samples`), api(`/api/trips/${id}/gps`)]);
  const v = state.vehicles.find(x => x.id === t.vehicleId);
  const s = t.summary || {};
  view.append(h(`<div class="row" style="justify-content:space-between"><h1>${esc(v?.name || "")} · ${fmtDate(t.startedAt)}</h1>
    <span class="muted">${esc(t.driver)}${t.protocol ? " · " + esc(t.protocol) : ""}</span></div>`));
  const [d, du] = distK(s.distanceKm); const [e, eu] = econ(s.lPer100km);
  const [ct, cu] = tempC(s.maxCoolantC);
  const tiles = [
    ["Duration", fmtDur(s.durationS), ""], ["Distance", num(d, 1), du], ["Economy (est.)", e, eu],
    ["Idle", s.idleFrac == null ? "–" : Math.round(s.idleFrac * 100), "%"], ["Resting battery", num(s.restV, 2), "V"],
    ["Cranking min", num(s.crankMinV, 2), "V"], ["Charging", num(s.runV, 2), "V"], ["Warm-up", s.warmupS == null ? "–" : num(s.warmupS / 60, 1), "min"],
    ["Max coolant", num(ct, 0), cu], ["Long trim idle", num(s.ltftIdle), "%"], ["Long trim cruise", num(s.ltftCruise), "%"],
    ["Cat switch ratio", num(s.catRatio, 2), ""],
  ];
  view.append(h(`<div class="panel tiles">${tiles.map(([k, val, u]) => `<div class="tile"><div class="k">${k}</div><div class="v">${val}<span class="u">${u}</span></div></div>`).join("")}</div>`));
  const info = await api("/api/info");
  const ins = h(`<div></div>`); view.append(ins);
  const showInsight = async () => {
    const got = await api(`/api/trips/${id}/insight`);
    if (got.length) { ins.innerHTML = insightCard(got[0]); return; }
    if (!info.claude || !t.summary) return;
    ins.innerHTML = `<div class="panel row"><button data-ask>Summarize this drive with Claude</button><a href="#" data-prev class="small">preview what's sent</a><span class="err"></span></div><pre class="preview" hidden></pre>`;
    $("[data-prev]", ins).onclick = async e => { e.preventDefault(); const pre = $(".preview", ins); pre.textContent = (await api(`/api/vehicles/${t.vehicleId}/insights/preview?trip=${id}`)).prompt; pre.hidden = false; };
    $("[data-ask]", ins).onclick = async e => {
      e.target.disabled = true; e.target.textContent = "Asking Claude…";
      try { await api(`/api/trips/${id}/insight`, { method: "POST" }); await showInsight(); }
      catch (err) { $(".err", ins).textContent = err.message; e.target.disabled = false; e.target.textContent = "Summarize this drive with Claude"; }
    };
  };
  ins.onclick = async e => { const d = e.target.dataset?.delInsight; if (d) { e.preventDefault(); if (confirm("Delete this summary?")) { await api(`/api/insights/${d}`, { method: "DELETE" }); showInsight(); } } };
  showInsight();
  if (gps.length) { const m = h(`<div class="panel"><div class="map"></div></div>`); view.append(m); map($(".map", m), gps); }
  if (!Object.keys(samples).length) {
    view.append(h(`<div class="empty">Detailed samples for this trip were rolled into long-term averages (older than the retention period). Its summary is kept above.</div>`));
  }
  const grid = h(`<div class="grid"></div>`); view.append(grid);
  for (const c of TRIP_CHARTS) {
    const keys = c.keys.filter(k => samples[k]?.length);
    if (!keys.length) continue;
    const box = h(`<div class="panel"><h3>${c.title}</h3><div class="chart"></div></div>`); grid.append(box);
    chart($(".chart", box), {
      series: keys.map(k => ({ label: `${label(k)} (${unitOf(k)})`, scale: c.right?.includes(k) ? "r" : "y", dec: c.dec ?? (k === "rpm" ? 0 : 1) })),
      data: align(samples, keys),
    });
  }
  if (t.userId === state.me.id || state.me.isAdmin) {
    const del = h(`<div style="margin-top:20px"><button class="danger">Delete this trip</button></div>`); view.append(del);
    $("button", del).onclick = async () => { if (confirm("Delete this trip and all its data?")) { await api(`/api/trips/${id}`, { method: "DELETE" }); location.hash = "#/trips"; } };
  }
}

// ---------- trends ----------
async function trends() {
  if (needVehicle()) return;
  const v = state.vehicles.find(x => x.id === state.vehicleId);
  view.append(h(`<h1>Trends · ${esc(v.name)}</h1>`));
  const [list, events] = await Promise.all([api(`/api/vehicles/${v.id}/trips?limit=5000`), api(`/api/vehicles/${v.id}/events`)]);
  const ts = list.filter(t => t.summary).sort((a, b) => a.startedAt - b.startedAt);
  const markers = events.filter(e => ["repair", "maintenance", "dtc_cleared", "dtc_returned"].includes(e.type))
    .map(e => ({ t: e.t, label: e.data.title || e.data.kind || (e.type === "dtc_cleared" ? "cleared " + (e.data.cleared || []).join(",") : e.type === "dtc_returned" ? e.data.code + " back" : e.type) }));
  if (!ts.length) { view.append(h(`<div class="empty">Trends appear after the first completed trip.</div>`)); }
  const x = ts.map(t => t.startedAt / 1000);
  const col = f => ts.map(t => { const r = f(t.summary); return r == null || isNaN(r) ? null : r; });
  const grid = h(`<div class="grid"></div>`); view.append(grid);
  const add = (title, help, series, data, extra = {}) => {
    if (!data.slice(1).some(c => c.some(v => v != null))) return;
    const box = h(`<div class="panel"><h3>${title}</h3><p class="help">${help}</p><div class="chart"></div></div>`); grid.append(box);
    chart($(".chart", box), { series, data: [x, ...data.slice(1)], points: true, markers, ...extra });
  };
  if (ts.length) {
    add("Battery", "Resting voltage before start, lowest voltage while cranking, and charging voltage. Falling cranking voltage is the earliest sign of a tired battery.",
      [{ label: "Resting V", dec: 2 }, { label: "Cranking min V", dec: 2 }, { label: "Charging V", dec: 2 }],
      [x, col(s => s.restV), col(s => s.crankMinV), col(s => s.runV)]);
    add("Fuel trims (warm engine)", "Lean at idle but normal at cruise usually means a vacuum leak; lean everywhere points to fuel delivery or the MAF.",
      [{ label: "Long idle %" }, { label: "Long cruise %" }, { label: "Short idle %", dash: true }, { label: "Short cruise %", dash: true }],
      [x, col(s => s.ltftIdle), col(s => s.ltftCruise), col(s => s.stftIdle), col(s => s.stftCruise)]);
    add(`Fuel economy (${econ(1)[1]}, estimated)`, "Estimated from airflow and speed. Logged fill-ups make it possible to check this estimate.",
      [{ label: econ(1)[1] }], [x, col(s => s.lPer100km == null || s.distanceKm < 3 ? null : (state.us ? 235.215 / s.lPer100km : s.lPer100km))]);
    add("Catalytic converter (rear/front O2 switching)", "Near 0 is healthy; climbing toward 1 means the converter is storing less oxygen. Rough with slow-polling cars, so watch the trend.",
      [{ label: "Ratio", dec: 2 }], [x, col(s => s.catRatio)]);
    add("Warm-up time from a cold start", "Minutes to reach 80 °C. A thermostat stuck open makes this creep up, especially in cold weather.",
      [{ label: "Minutes" }, { label: `Start temp (${tempC(0)[1]})`, scale: "r", dec: 0 }],
      [x, col(s => s.warmupS == null ? null : s.warmupS / 60), col(s => s.startCoolantC == null ? null : tempC(s.startCoolantC)[0])]);
    add("Idle time", "Share of engine-on time spent stationary.", [{ label: "Idle %", dec: 0 }], [x, col(s => s.idleFrac == null ? null : s.idleFrac * 100)]);

    // Weekly distance
    const weeks = new Map();
    for (const t of ts) { const d = new Date(t.startedAt); d.setHours(0, 0, 0, 0); d.setDate(d.getDate() - d.getDay()); const k = d.getTime(); weeks.set(k, (weeks.get(k) || 0) + (t.summary.distanceKm || 0)); }
    const wk = [...weeks.entries()].sort((a, b) => a[0] - b[0]);
    const box = h(`<div class="panel"><h3>Distance per week</h3><div class="chart"></div></div>`); grid.append(box);
    chart($(".chart", box), { series: [{ label: distK(0)[1], paths: uPlot.paths.bars({ size: [0.6, 40] }), dec: 0 }], data: [wk.map(w => w[0] / 1000), wk.map(w => distK(w[1])[0])], markers });
  }

  // Any value over time
  const anyBox = h(`<div class="panel"><h3>Any value over time</h3>
    <div class="row"><label>Value<select name="k">${Object.keys(META).map(k => `<option value="${k}">${esc(label(k))}</option>`).join("")}</select></label>
    <label>Per<select name="b"><option value="3600000">hour</option><option value="86400000" selected>day</option><option value="604800000">week</option></select></label>
    <label>Range<select name="r"><option value="30">30 days</option><option value="90" selected>90 days</option><option value="365">1 year</option><option value="3650">all</option></select></label></div>
    <p class="help">Average with min/max, across all trips. Works past the raw-data retention period using per-minute rollups.</p><div class="chart"></div></div>`);
  view.append(anyBox);
  const draw = async () => {
    const k = $("[name=k]", anyBox).value, b = $("[name=b]", anyBox).value, days = +$("[name=r]", anyBox).value;
    const rows = await api(`/api/vehicles/${v.id}/series?k=${k}&bucket=${b}&from=${Date.now() - days * 86400000}`);
    const el = $(".chart", anyBox); el.innerHTML = "";
    if (!rows.length) { el.append(h(`<div class="empty">No data for this value in that range.</div>`)); return; }
    chart(el, {
      series: [{ label: `Avg (${unitOf(k)})` }, { label: "Min", dash: true, color: "#56d4dd" }, { label: "Max", dash: true, color: "#ff7b72" }],
      data: [rows.map(r => r[0] / 1000), rows.map(r => cv(k, r[1])), rows.map(r => cv(k, r[2])), rows.map(r => cv(k, r[3]))], points: rows.length < 60, markers,
    });
  };
  anyBox.onchange = draw; $("[name=k]", anyBox).value = "ltft1"; draw();
}

// ---------- Claude insights ----------
/** Tiny Markdown renderer for Claude's summaries: headings, bullets, bold, italics, code. Escapes everything first. */
function md(src) {
  const inline = t => esc(t).replace(/\*\*(.+?)\*\*/g, "<b>$1</b>").replace(/(^|[^*])\*(?!\s)(.+?)\*/g, "$1<i>$2</i>").replace(/`([^`]+)`/g, "<code>$1</code>");
  let html = "", list = false;
  for (const line of src.split("\n")) {
    const l = line.trimEnd();
    const bullet = l.match(/^\s*[-*•]\s+(.*)/);
    if (bullet) { if (!list) { html += "<ul>"; list = true; } html += `<li>${inline(bullet[1])}</li>`; continue; }
    if (list) { html += "</ul>"; list = false; }
    const head = l.match(/^(#{1,4})\s+(.*)/);
    if (head) html += `<h3>${inline(head[2])}</h3>`;
    else if (l.trim()) html += `<p>${inline(l)}</p>`;
  }
  return html + (list ? "</ul>" : "");
}
const KIND_LABEL = { drive: "Drive", week: "Week", month: "Month" };
function insightCard(i) {
  const range = i.kind === "drive" ? fmtDate(i.periodStart) : i.kind === "month"
    ? new Date(i.periodStart).toLocaleDateString([], { month: "long", year: "numeric" })
    : `${fmtDay(i.periodStart)} – ${fmtDay(i.periodEnd - 1)}`;
  return `<div class="panel"><div class="row" style="justify-content:space-between"><h3 style="margin:0">${KIND_LABEL[i.kind] || esc(i.kind)} · ${range}</h3>
    <span class="muted small">${esc(i.model)} · ${i.inputTokens + i.outputTokens} tokens · ${fmtDate(i.createdAt)}
    ${i.tripId ? ` · <a href="#/trip/${esc(i.tripId)}">trip</a>` : ""} · <a href="#" data-del-insight="${i.id}">delete</a></span></div>
    <div class="md">${md(i.text)}</div></div>`;
}

async function insights() {
  if (needVehicle()) return;
  const v = state.vehicles.find(x => x.id === state.vehicleId);
  const info = await api("/api/info");
  view.append(h(`<h1>Insights · ${esc(v.name)}</h1>`));
  if (!info.claude) {
    view.append(h(`<div class="panel"><h3>Claude summaries are off</h3><p class="help">Set <code>ANTHROPIC_API_KEY</code> on the server (Unraid template → "Anthropic API key") to get weekly and monthly summaries written by Claude. Only per-trip summary numbers are sent; never GPS, VIN, names or notes. You can preview exactly what would be sent below.</p></div>`));
  } else {
    view.append(h(`<p class="help">Written by ${esc(info.claudeModel)} from per-trip summary numbers only: no GPS, VIN, names or notes. ${[info.claudeWeekly && "Weekly", info.claudeMonthly && "monthly"].filter(Boolean).join(" and ") || "No"} summaries are made automatically after each period ends.</p>`));
  }
  const tools = h(`<div class="panel"><div class="row">
    <label>Period<select name="kind"><option value="week_so_far">This week so far</option><option value="week">Last full week</option><option value="month">Last full month</option></select></label>
    ${info.claude ? `<button data-gen>Summarize now</button>` : ""}<button class="ghost" data-preview>Preview what's sent</button><span class="err"></span></div>
    <pre class="preview" hidden></pre></div>`);
  view.append(tools);
  const list = h(`<div></div>`); view.append(list);
  const load = async () => {
    const items = await api(`/api/vehicles/${v.id}/insights`);
    list.innerHTML = items.length ? items.map(insightCard).join("") : `<div class="empty">No summaries yet.</div>`;
  };
  list.onclick = async e => {
    const id = e.target.dataset?.delInsight; if (!id) return; e.preventDefault();
    if (confirm("Delete this summary?")) { await api(`/api/insights/${id}`, { method: "DELETE" }); load(); }
  };
  $("[data-preview]", tools).onclick = async () => {
    const pre = $(".preview", tools);
    pre.textContent = (await api(`/api/vehicles/${v.id}/insights/preview?kind=${$("[name=kind]", tools).value}`)).prompt; pre.hidden = false;
  };
  const gen = $("[data-gen]", tools);
  if (gen) gen.onclick = async () => {
    gen.disabled = true; gen.textContent = "Asking Claude…"; $(".err", tools).textContent = "";
    try { await api(`/api/vehicles/${v.id}/insights`, { method: "POST", body: { kind: $("[name=kind]", tools).value } }); await load(); }
    catch (err) { $(".err", tools).textContent = err.message; }
    finally { gen.disabled = false; gen.textContent = "Summarize now"; }
  };
  await load();
}

// ---------- log ----------
const EVENT_LABEL = { fillup: "Fill-up", repair: "Repair", maintenance: "Maintenance", note: "Note", dtc: "Trouble codes", dtc_cleared: "Codes cleared",
  dtc_returned: "Code came back", ready: "Inspection ready", codes_gone: "Codes gone" };
function freezeText(f) {
  if (!f) return "";
  const parts = Object.entries(f).filter(([k]) => k !== "code").map(([k, v]) => { const [val, u] = conv(META[k]?.[1] || "", v); return `${esc(label(k))} ${num(val, k === "rpm" || k === "speed" ? 0 : 1)}${esc(u)}`; });
  return `<div class="small muted">Freeze frame${f.code ? " (" + esc(f.code) + ")" : ""}: ${parts.join(", ")}</div>`;
}
function describeEvent(e) {
  const d = e.data || {};
  const money = x => x == null ? "" : ` · $${(+x).toFixed(2)}`;
  switch (e.type) {
    case "fillup": { const g = d.liters == null ? "" : state.us ? `${(d.liters * 0.264172).toFixed(2)} gal` : `${(+d.liters).toFixed(2)} L`; return `${g}${money(d.price)}${d.full ? " · full tank" : ""}${d.station ? " · " + esc(d.station) : ""}`; }
    case "repair": return `${esc(d.title || "")}${money(d.cost)}${d.notes ? " — " + esc(d.notes) : ""}`;
    case "maintenance": return `${esc(d.kind || "")}${money(d.cost)}${d.notes ? " — " + esc(d.notes) : ""}`;
    case "note": return esc(d.text || "");
    case "dtc": return ([...(d.stored || []), ...(d.pending || []).map(c => c + " (pending)")].map(c => `<span class="badge bad">${esc(c)}</span>`).join("") || "No codes") + freezeText(d.freezeFrame);
    case "dtc_cleared": return `${(d.cleared || []).length ? "Cleared " + (d.cleared || []).map(c => `<span class="badge">${esc(c)}</span>`).join("") : "Clear attempted; nothing went"} <span class="muted">(${esc(d.method || "all")})</span>`
      + ((d.remaining || []).length ? ` · still present: ${(d.remaining || []).map(c => `<span class="badge bad">${esc(c)}</span>`).join("")}` : "") + freezeText(d.freezeFrame);
    case "dtc_returned": return `<span class="badge bad">${esc(d.code)}</span> came back ${num(d.days, 0)} day(s) after clearing`;
    case "ready": return `All readiness monitors complete again, ${num(d.days, 0)} day(s) after clearing: ready for an emissions inspection`;
    case "codes_gone": return `${(d.codes || []).map(c => `<span class="badge">${esc(c)}</span>`).join("")} no longer present (${esc(d.likely || "cleared elsewhere")})`;
    default: return esc(JSON.stringify(d));
  }
}

async function log() {
  if (needVehicle()) return;
  const v = state.vehicles.find(x => x.id === state.vehicleId);
  view.append(h(`<h1>Log · ${esc(v.name)}</h1>`));
  const dist = state.us ? "mi" : "km", vol = state.us ? "gal" : "L";
  const form = h(`<form class="panel">
    <div class="row"><label>Type<select name="type"><option value="fillup">Fill-up</option><option value="repair">Repair</option><option value="maintenance">Maintenance</option><option value="note">Note</option></select></label>
    <label>When<input name="t" type="datetime-local" required></label>
    <label>Odometer (${dist})<input name="odo" type="number" step="0.1" min="0"></label></div>
    <div class="row f fillup"><label>Amount (${vol})<input name="vol" type="number" step="0.001" min="0"></label><label>Total price ($)<input name="price" type="number" step="0.01" min="0"></label>
      <label>Station<input name="station"></label><label style="flex-direction:row;align-items:center;gap:6px"><input name="full" type="checkbox" checked> Filled to full</label></div>
    <div class="row f repair"><label style="flex:1">What was done<input name="title" placeholder="e.g. Replaced gas cap"></label><label>Cost ($)<input name="cost" type="number" step="0.01" min="0"></label></div>
    <div class="row f maintenance"><label>Kind<select name="kind"><option>Oil change</option><option>Tire rotation</option><option>Air filter</option><option>Spark plugs</option><option>Battery</option><option>Brakes</option><option>Coolant</option><option>Other</option></select></label><label>Cost ($)<input name="mcost" type="number" step="0.01" min="0"></label></div>
    <label style="margin-top:8px">Notes<textarea name="notes"></textarea></label>
    <div class="row" style="margin-top:8px"><button>Add entry</button><span class="err"></span></div></form>`);
  view.append(form);
  const now = new Date(); now.setMinutes(now.getMinutes() - now.getTimezoneOffset()); form.t.value = now.toISOString().slice(0, 16);
  const showFields = () => form.querySelectorAll(".f").forEach(el => el.hidden = !el.classList.contains(form.type.value));
  form.type.onchange = showFields; showFields();
  form.onsubmit = async e => {
    e.preventDefault();
    const n = x => x === "" ? null : +x;
    const type = form.type.value; const notes = form.notes.value.trim();
    const data = type === "fillup" ? { liters: n(form.vol.value) == null ? null : (state.us ? n(form.vol.value) / 0.264172 : n(form.vol.value)), price: n(form.price.value), full: form.full.checked, station: form.station.value, notes }
      : type === "repair" ? { title: form.title.value, cost: n(form.cost.value), notes }
      : type === "maintenance" ? { kind: form.kind.value, cost: n(form.mcost.value), notes }
      : { text: notes };
    const odo = n(form.odo.value);
    try {
      await api("/api/events", { method: "POST", body: { id: uuid(), vehicleId: v.id, t: new Date(form.t.value).getTime(), type, odometerKm: odo == null ? null : (state.us ? odo / 0.621371 : odo), data } });
      route();
    } catch (err) { $(".err", form).textContent = err.message; }
  };

  const events = await api(`/api/vehicles/${v.id}/events`);
  if (!events.length) { view.append(h(`<div class="empty">Nothing logged yet.</div>`)); return; }
  const rows = events.map(e => {
    const [o, ou] = distK(e.odometerKm);
    const mine = e.userId === state.me.id || state.me.isAdmin;
    return `<tr><td>${fmtDate(e.t)}</td><td>${EVENT_LABEL[e.type] || esc(e.type)}</td><td style="white-space:normal">${describeEvent(e)}</td>
      <td>${e.odometerKm == null ? "" : num(o, 0) + " " + ou}</td><td>${esc(e.author)}</td><td>${mine ? `<button class="ghost small" data-del="${esc(e.id)}">Delete</button>` : ""}</td></tr>`;
  }).join("");
  const table = h(`<div class="panel scroll"><table><thead><tr><th>When</th><th>Type</th><th>Details</th><th>Odometer</th><th>By</th><th></th></tr></thead><tbody>${rows}</tbody></table></div>`);
  table.onclick = async e => { const id = e.target.dataset?.del; if (id && confirm("Delete this entry?")) { await api(`/api/events/${id}`, { method: "DELETE" }); route(); } };
  view.append(table);
}

// ---------- garage ----------
async function garage(editId) {
  await loadVehicles();
  view.append(h(`<h1>Garage</h1>`));
  const rows = state.vehicles.map(v => `<tr><td>${esc(v.name)}</td><td>${esc([v.year, v.make, v.model].filter(Boolean).join(" "))}</td>
    <td class="small">${esc(v.vin || "–")}</td><td class="small">${esc(v.adapterMac || "–")}</td><td><a href="#/garage/${v.id}">Edit</a></td></tr>`).join("");
  view.append(h(`<div class="panel scroll"><table><thead><tr><th>Name</th><th>Vehicle</th><th>VIN</th><th>Adapter</th><th></th></tr></thead>
    <tbody>${rows || `<tr><td colspan="5" class="muted">No vehicles yet.</td></tr>`}</tbody></table></div>`));
  const v = state.vehicles.find(x => x.id === +editId) || { id: 0, name: "", make: "", model: "", notes: "" };
  const form = h(`<form class="panel"><h3>${v.id ? "Edit " + esc(v.name) : "Add a vehicle"}</h3>
    <div class="row"><label>Name<input name="name" required value="${esc(v.name)}" placeholder="Corolla"></label>
    <label>Year<input name="year" type="number" min="1980" max="2100" value="${esc(v.year ?? "")}"></label>
    <label>Make<input name="make" value="${esc(v.make)}"></label><label>Model<input name="model" value="${esc(v.model)}"></label></div>
    <div class="row" style="margin-top:8px"><label>VIN<input name="vin" maxlength="17" value="${esc(v.vin ?? "")}" placeholder="read automatically on newer cars"></label>
    <label>Adapter Bluetooth MAC<input name="mac" value="${esc(v.adapterMac ?? "")}" placeholder="66:1E:87:C6:A5:BE"></label>
    <label>Engine (L)<input name="disp" type="number" step="0.1" value="${esc(v.displacementL ?? "")}"></label>
    <label>Tank (${state.us ? "gal" : "L"})<input name="tank" type="number" step="0.1" value="${esc(v.tankL == null ? "" : state.us ? (v.tankL * 0.264172).toFixed(1) : v.tankL)}"></label></div>
    <label style="margin-top:8px">Notes<textarea name="notes">${esc(v.notes)}</textarea></label>
    <div class="row" style="margin-top:8px"><button>${v.id ? "Save" : "Add vehicle"}</button>${v.id ? `<button type="button" class="danger" data-archive>Remove</button><a href="#/garage">Cancel</a>` : ""}<span class="err"></span></div></form>`);
  view.append(form);
  form.onsubmit = async e => {
    e.preventDefault();
    const n = x => x === "" ? null : +x;
    const body = { id: v.id, name: form.name.value.trim(), make: form.make.value.trim(), model: form.model.value.trim(), year: n(form.year.value),
      vin: form.vin.value.trim() || null, adapterMac: form.mac.value.trim().toUpperCase() || null, displacementL: n(form.disp.value),
      tankL: n(form.tank.value) == null ? null : state.us ? n(form.tank.value) / 0.264172 : n(form.tank.value), odometerKm: v.odometerKm ?? null, notes: form.notes.value };
    try {
      const saved = await api(v.id ? `/api/vehicles/${v.id}` : "/api/vehicles", { method: v.id ? "PUT" : "POST", body });
      state.vehicleId = saved.id; localStorage.setItem("motus.vehicle", saved.id); location.hash = "#/garage"; route();
    } catch (err) { $(".err", form).textContent = err.message; }
  };
  // Raw "Scan this car" reports for the selected vehicle.
  const sv = state.vehicles.find(x => x.id === state.vehicleId);
  if (sv) {
    const scans = await api(`/api/vehicles/${sv.id}/scans`);
    const box = h(`<div class="panel"><h3>Car scans · ${esc(sv.name)}</h3>
      <p class="help">Made with "Scan this car" on the app's Codes tab: everything the car answered, read-only, VIN left out.</p>
      ${scans.length ? `<table><tbody>${scans.map(x => `<tr><td>${fmtDate(x.takenAt)}</td><td>${esc(x.protocol)}</td><td>${x.answered} of ${x.queries} answered</td><td>${esc(x.by)}</td>
        <td><button class="ghost" data-scan="${x.id}">Download</button></td></tr>`).join("")}</tbody></table>` : `<div class="muted">No scans yet.</div>`}</div>`);
    box.onclick = async e => {
      const id = e.target.dataset?.scan; if (!id) return;
      const json = await api(`/api/scans/${id}`);
      const a = document.createElement("a");
      a.href = URL.createObjectURL(new Blob([JSON.stringify(json, null, 2)], { type: "application/json" }));
      a.download = `motus-scan-${sv.name.replace(/[^A-Za-z0-9]+/g, "-")}-${id}.json`; a.click(); URL.revokeObjectURL(a.href);
    };
    view.append(box);
  }
  const arch = $("[data-archive]", form);
  if (arch) arch.onclick = async () => { if (confirm(`Remove ${v.name}? Its trips stay in the database but it disappears from the app.`)) { await api(`/api/vehicles/${v.id}`, { method: "DELETE" }); location.hash = "#/garage"; route(); } };
}

// ---------- account ----------
async function account() {
  view.append(h(`<h1>Account</h1>`));
  const info = await api("/api/info");
  const pw = h(`<form class="panel"><h3>Signed in as ${esc(state.me.displayName)} (${esc(state.me.username)})${state.me.isAdmin ? " · admin" : ""}</h3>
    <div class="row"><label>Current password<input name="cur" type="password" required autocomplete="current-password"></label>
    <label>New password<input name="new" type="password" required minlength="8" autocomplete="new-password"></label>
    <button>Change password</button><button type="button" class="ghost" data-logout>Log out</button><span class="err"></span></div>
    <p class="help" style="margin-top:10px">Changing your password signs out every device, including the app.</p></form>`);
  view.append(pw);
  $("[data-logout]", pw).onclick = logout;
  pw.onsubmit = async e => {
    e.preventDefault();
    try { await api("/api/me/password", { method: "POST", body: { current: pw.cur.value, new: pw.new.value } }); alert("Password changed. Please log in again."); logout(); }
    catch (err) { $(".err", pw).textContent = err.message; }
  };
  if (state.me.isAdmin) {
    const users = await api("/api/users");
    const rows = users.map(u => `<tr><td>${esc(u.username)}</td><td>${esc(u.displayName)}</td><td>${u.isAdmin ? "admin" : ""}</td>
      <td>${u.id === state.me.id ? "" : `<button class="ghost" data-reset="${u.id}">Reset password</button> <button class="danger" data-del="${u.id}">Delete</button>`}</td></tr>`).join("");
    const box = h(`<div class="panel"><h3>Users</h3><div class="scroll"><table><tbody>${rows}</tbody></table></div>
      <form class="row" style="margin-top:12px"><label>Username<input name="u" required pattern="[A-Za-z0-9._\\-]{2,32}"></label>
      <label>Display name<input name="d"></label><label>Password<input name="p" type="password" required minlength="8"></label>
      <label style="flex-direction:row;align-items:center;gap:6px"><input name="a" type="checkbox"> Admin</label><button>Add user</button><span class="err"></span></form></div>`);
    view.append(box);
    const f = $("form", box);
    f.onsubmit = async e => {
      e.preventDefault();
      try { await api("/api/users", { method: "POST", body: { username: f.u.value, displayName: f.d.value, password: f.p.value, isAdmin: f.a.checked } }); route(); }
      catch (err) { $(".err", f).textContent = err.message; }
    };
    box.onclick = async e => {
      const r = e.target.dataset?.reset, d = e.target.dataset?.del;
      if (r) { const p = prompt("New password (at least 8 characters):"); if (p) { try { await api(`/api/users/${r}/password`, { method: "POST", body: { username: "", password: p } }); alert("Password reset."); } catch (err) { alert(err.message); } } }
      if (d && confirm("Delete this user? Their trips are reassigned to an admin.")) { await api(`/api/users/${d}`, { method: "DELETE" }); route(); }
    };
  }
  view.append(h(`<p class="muted small">Mōtus server ${esc(info.version)} · raw samples kept ${info.rawRetentionDays} days, then per-minute averages</p>`));
}

route();
