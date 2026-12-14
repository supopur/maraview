'use strict';
// Minimal MaraProt v1 client over POST /api/mara.
(() => {
const OP = {INFO: 0x02, READ: 0x32, WRITE: 0x33};
const POLL_MS = 400, BATCH = 49, PIN_IDLE_MS = 5 * 60000, MIN_ENHANCED_VERSION = '1.2.1';
const VM_STATES = ['STOPPED', 'RUNNING', 'PAUSED', 'FAULT', 'E-STOP', 'WATCH'];
const SIZE = [1, 4, 8, 4];          // BOOL, INT, LONG, FLOAT (slot id bits 14..15)
const $ = id => document.getElementById(id);
const values = {};                  // slot id -> number
let seq = 0, online = false, programOk = HMI.crc == null, noProgram = false, vmState = -1, pin = null, pinUsed = 0;
let queue = Promise.resolve();

function crc16(b, n) {
  let c = 0xFFFF;
  for (let i = 0; i < n; i++) {
    c ^= b[i] << 8;
    for (let k = 0; k < 8; k++) c = (c & 0x8000 ? (c << 1) ^ 0x1021 : c << 1) & 0xFFFF;
  }
  return c;
}

async function exchange(op, payload, secret) {
  const n = payload.length, f = new Uint8Array(12 + n), v = new DataView(f.buffer);
  seq = (seq + 1) & 0xFFFF;
  f.set([0x4D, 0x50, 0x10, 0]);
  v.setUint16(4, seq, true);
  f[6] = op;
  v.setUint16(8, n, true);
  f.set(payload, 10);
  v.setUint16(10 + n, crc16(f, 10 + n), true);
  const headers = {'Content-Type': 'application/octet-stream'};
  if (secret != null) headers['X-Hmi-Pin'] = secret;
  const res = await fetch('/api/mara', {method: 'POST', headers, body: f, signal: AbortSignal.timeout(3000)});
  if (res.status === 401) throw new Error('auth');
  if (!res.ok) throw new Error('HTTP ' + res.status);
  const r = new Uint8Array(await res.arrayBuffer()), rv = new DataView(r.buffer);
  if (r.length < 12) throw new Error('short reply');
  const len = rv.getUint16(8, true);
  if (r.length < 12 + len || rv.getUint16(10 + len, true) !== crc16(r, 10 + len) ||
      rv.getUint16(4, true) !== seq || r[6] !== op) throw new Error('bad reply');
  if (r[7] !== 0) throw new Error('PLC status ' + r[7]);
  return new DataView(r.buffer, 10, len);
}

// One request at a time keeps the PLC's socket count low and writes ordered.
function send(op, payload, secret) {
  const p = queue.then(() => exchange(op, payload, secret));
  queue = p.catch(() => {});
  return p;
}

// ---- reading ----------------------------------------------------------------------------------
const slots = [...new Set(Object.values(HMI.tags).map(t => t.s))];

async function checkProgram() {
  const info = await send(OP.INFO, []);
  vmState = info.getUint8(11);
  if (HMI.crc != null) {
    const crc = info.getUint32(12, true);
    noProgram = crc === 0;
    programOk = crc === HMI.crc;
  }
}

async function readAll() {
  for (let i = 0; i < slots.length; i += BATCH) {
    const part = slots.slice(i, i + BATCH);
    const req = new Uint8Array(2 + 2 * part.length), v = new DataView(req.buffer);
    v.setUint16(0, part.length, true);
    part.forEach((s, k) => v.setUint16(2 + 2 * k, s, true));
    const r = await send(OP.READ, req);
    let pos = 2;
    for (let k = r.getUint16(0, true); k > 0; k--) {
      const s = r.getUint16(pos, true), type = s >> 14;
      pos += 2;
      values[s] = type === 0 ? r.getUint8(pos) : type === 1 ? r.getInt32(pos, true)
          : type === 2 ? Number(r.getBigInt64(pos, true)) : r.getFloat32(pos, true);
      pos += SIZE[type];
    }
  }
}

let cycle = 0;
async function poll() {
  try {
    if (cycle++ % 10 === 0 || !programOk) await checkProgram();
    if (programOk) {
      await readAll();
      sample();
    }
    online = true;
  } catch (e) {
    online = false;
    cycle = 0;
  }
  render();
  setTimeout(poll, online ? POLL_MS : 2000);
}

// ---- display ----------------------------------------------------------------------------------
// Trend history lives only in this browser tab; the PLC just answers the normal live reads.
const RANGES = [[1, '1 min'], [5, '5 min'], [15, '15 min'], [60, '1 h'], [240, '4 h'], [480, '8 h']];
const KEEP_MS = RANGES.at(-1)[0] * 60000;   // everything is kept, so a longer range shows past data
const GAP_MS = 5000;                        // longer silence breaks the line
const TREND_COLUMNS = 150;
const history = {};                 // widget id -> [time ms, value]
const trends = HMI.bind.filter(b => b.k === 'w' && b.w === 'TrendChart')
    .filter((b, i, all) => all.findIndex(o => o.t === b.t) === i);   // one history per tag
const trendBinds = HMI.bind.filter(b => b.k === 'w' && b.w === 'TrendChart');
let rangeMin = 1;

function sample() {
  const now = Date.now();
  for (const b of trends) {
    if (!b.t) continue;
    const h = history[b.t] ??= [];
    h.push([now, values[HMI.tags[b.t].s]]);
    if (h[0][0] < now - KEEP_MS - 60000) {     // trim once a minute, not on every sample
      h.splice(0, h.findIndex(p => p[0] >= now - KEEP_MS));
    }
  }
}

// One column keeps its lowest and highest sample, so short spikes survive long ranges.
function trendPath(b) {
  const h = history[b.t] || [], span = rangeMin * 60000, start = Date.now() - span;
  const y = v => b.height - 4 - ratio(b, v) * (b.height - 8);
  const step = (b.width - 8) / TREND_COLUMNS;
  let d = '', column = null, low, high, last, previous = -Infinity;
  const flush = () => {
    if (column === null) return;
    const x = 4 + column * step;
    d += `${d && !d.endsWith(' ') ? 'L' : 'M'}${x},${y(low)}L${x},${y(high)}L${x},${y(last)}`;
    column = null;
  };
  let first = h.length;
  while (first > 0 && h[first - 1][0] >= start) first--;
  for (let i = first; i < h.length; i++) {
    const [t, v] = h[i], c = Math.min(TREND_COLUMNS, Math.floor((t - start) / span * TREND_COLUMNS));
    const gap = t - previous > GAP_MS;
    if (gap || c !== column) flush();
    if (gap && d) d += ' ';
    if (column === null) { column = c; low = high = v; }
    low = Math.min(low, v);
    high = Math.max(high, v);
    last = v;
    previous = t;
  }
  flush();
  return d;
}

function setupRange() {
  if (!trendBinds.length) return;
  const select = $('range');
  select.append(...RANGES.map(([minutes, label]) => new Option(label, minutes)));
  try {
    const saved = Number(localStorage.getItem('hmi.trendMin'));
    if (RANGES.some(r => r[0] === saved)) rangeMin = saved;
  } catch (e) { /* storage blocked: keep the default */ }
  select.value = rangeMin;
  select.addEventListener('change', () => {
    rangeMin = Number(select.value);
    try { localStorage.setItem('hmi.trendMin', rangeMin); } catch (e) { }
    render();
  });
  $('rangeBox').hidden = false;
}

// Position of v within the widget's range, 0..1.
const ratio = (b, v) => v === undefined || b.max <= b.min ? 0 : Math.min(1, Math.max(0, (v - b.min) / (b.max - b.min)));

function widget(el, b) {
  const v = b.drag !== undefined ? b.drag : val(b.t), text = $(b.id + 't');
  el.classList.toggle('active', !!v);
  el.classList.toggle('nodata', b.w !== 'TextLabel' && v === undefined);
  const show = s => { if (text) text.textContent = v === undefined ? '---' : s; };
  const number = () => formatValue(b.t, b.dec, true, b.u);
  if (b.w === 'PushButton') {
    show(v ? (b.on || 'ON') : (b.off || 'OFF'));
  } else if (b.w === 'EStopMushroom') {
    show(v ? 'STOP' : '');
  } else if (b.w === 'SelectorSwitch') {
    const bool = b.t && HMI.tags[b.t].s >> 14 === 0;
    const pos = v === undefined ? 0 : bool ? (v ? 1 : -1) : Math.min(2, Math.max(0, Math.round(v))) - 1;
    $(b.id + 'k').setAttribute('transform', `rotate(${v === undefined ? 0 : pos * 45} ${b.width / 2} ${b.height / 2})`);
    show(bool ? (v ? 'ON' : 'OFF') : String(Math.round(v)));
  } else if (b.w === 'TextLabel') {
    text.textContent = b.parts.map(p => typeof p === 'string' ? p : p.t == null ? '---' : formatValue(p.t, p.d ?? -1, !!p.u)).join('');
    if (b.fit) {
      text.style.fontSize = b.fs + 'px';
      const len = text.getComputedTextLength();
      if (len > b.fit) text.style.fontSize = Math.max(6, b.fs * b.fit / len) + 'px';
    }
  } else if (b.w === 'StateIndicator') {
    const state = v === undefined ? null
        : b.states.find(s => !s.any && Math.abs(s.v - v) < 1e-6) || b.states.find(s => s.any);
    const box = $(b.id + 'f');
    box.style.fill = state && state.c ? state.c : '';
    text.textContent = v === undefined ? '---' : state ? state.t : String(v);
    if (!b.tc) text.style.fill = state && state.c ? contrast(state.c) : '';
  } else if (b.w === 'ToggleSwitch') {
    const [x0, , tw, th] = b.tg;
    $(b.id + 'm').setAttribute('cx', v ? x0 + tw - th / 2 : x0 + th / 2);
    text.setAttribute('x', v ? x0 + (tw - th) / 2 : x0 + th + (tw - th) / 2);
    show(v ? (b.on || 'ON') : (b.off || 'OFF'));
  } else if (b.w === 'Gauge') {
    const s = Math.max(3, Math.min(b.width, b.height) * 0.12), r = Math.min(b.width, b.height) / 2 - s / 2 - 1;
    const f = v === undefined ? 0 : ratio(b, v);
    $(b.id + 'l').setAttribute('d', f > 0.001 ? arc(b.width / 2, b.height / 2, r, 135, 135 + 270 * f) : '');
    show(number());
  } else if (b.w === 'Slider') {
    const [x0, y0, x1, y1] = b.geo, f = v === undefined ? 0 : ratio(b, v);
    const x = x0 + (x1 - x0) * f, y = y0 + (y1 - y0) * f;
    $(b.id + 'm').setAttribute('cx', x);
    $(b.id + 'm').setAttribute('cy', y);
    $(b.id + 'l').setAttribute('x2', x);
    $(b.id + 'l').setAttribute('y2', y);
    show(number());
  } else {
    show(v === undefined ? '' : number());
    if (b.w === 'BarGraph') {
      const bar = $(b.id + 'l');
      if (b.o === 'h') {
        bar.setAttribute('width', ratio(b, v) * Math.max(0, b.width - 6));
      } else {
        const height = ratio(b, v) * Math.max(0, b.height - 6);
        bar.setAttribute('y', b.height - 3 - height);
        bar.setAttribute('height', height);
      }
    } else if (b.w === 'TrendChart') {
      $(b.id + 'l').setAttribute('d', trendPath(b));
      $(b.id + 'r').textContent = RANGES.find(r => r[0] === rangeMin)[1];
    }
  }
}

const live = () => online && programOk;
const val = name => name && live() ? values[HMI.tags[name].s] : undefined;
const on = name => !!val(name);

function severity(name) {           // 2 = alarm, 1 = warning
  const t = HMI.tags[name], a = t && t.a, v = val(name);
  if (!a || v === undefined) return 0;
  if ((a.fault && v !== 0) || v >= a.hh || v <= a.ll) return 2;
  return v >= a.h || v <= a.l ? 1 : 0;
}

// dec < 0: automatic (floats with one decimal); unit overrides the tag's engineering unit.
function formatValue(name, dec = -1, withUnit = false, unit) {
  const t = HMI.tags[name], v = val(name);
  if (!t || v === undefined) return '---';
  if (t.bool || t.s >> 14 === 0) return v ? 'ON' : 'OFF';
  const text = dec >= 0 ? v.toFixed(dec) : t.s >> 14 === 3 ? v.toFixed(1) : String(v);
  const u = unit || t.u;
  return withUnit && u ? text + ' ' + u : text;
}
const format = name => formatValue(name, -1, true);

const contrast = hex => {
  const n = parseInt(hex.slice(1), 16);
  return 0.299 * (n >> 16) + 0.587 * ((n >> 8) & 255) + 0.114 * (n & 255) < 140 ? '#fff' : '#14171a';
};

// SVG arc on a circle, angles in degrees clockwise from 3 o'clock.
function arc(cx, cy, r, a0, a1) {
  const p = a => [cx + r * Math.cos(a * Math.PI / 180), cy + r * Math.sin(a * Math.PI / 180)];
  const [x0, y0] = p(a0), [x1, y1] = p(a1);
  return `M${x0},${y0}A${r},${r} 0 ${a1 - a0 > 180 ? 1 : 0} 1 ${x1},${y1}`;
}

let render = function () {
  document.body.classList.toggle('stale', !live());
  const stLabel = vmState >= 0 && VM_STATES[vmState] ? ' · ' + VM_STATES[vmState] : '';
  $('conn').textContent = online ? 'online' + stLabel : 'offline';
  const msg = !online ? 'No communication with the PLC.'
      : noProgram ? 'No program loaded on the PLC.'
      : !programOk ? 'PLC program has changed. Redeploy the HMI from Maraview.'
      : vmState === 4 ? 'PLC is in E-STOP.'
      : vmState === 3 ? 'PLC is in FAULT.' : '';
  $('banner').textContent = msg;
  $('banner').hidden = !msg;
  for (const b of HMI.bind) {
    const el = $(b.id);
    if (!el) continue;
    if (b.k === 'text') {
      el.textContent = format(b.t);
    } else if (b.k === 'state') {
      const sev = Math.max(0, ...[b.value, b.run, b.open].filter(Boolean).map(severity));
      const fault = on(b.fault) || sev === 2;
      el.classList.toggle('fault', fault);
      el.classList.toggle('warn', !fault && (on(b.warn) || sev === 1));
      el.classList.toggle('run', on(b.run) || on(b.open) || val(b.speed) > 0);
    } else if (b.k === 'level') {
      const v = val(b.t), span = b.max - b.min;
      const f = v === undefined || span <= 0 ? 0 : Math.min(1, Math.max(0, (v - b.min) / span));
      const height = f * Math.max(0, b.h - 4);
      el.setAttribute('y', b.h - 2 - height);
      el.setAttribute('height', height);
    } else if (b.k === 'w') {
      widget(el, b);
    } else if (b.k === 'ind') {
      el.classList.toggle('on', on(b.t));
    } else if (b.k === 'flow') {
      el.classList.toggle('flow', on(b.t));
    }
  }
  const list = Object.keys(HMI.tags).map(n => [severity(n), HMI.tags[n].a]).filter(x => x[0]).sort((a, b) => b[0] - a[0]);
  $('alarms').replaceChildren(...list.map(([sev, a]) => {
    const d = document.createElement('div');
    d.className = sev === 2 ? 'al' : 'wr';
    d.textContent = a.msg;
    return d;
  }));
};

// ---- operator actions -------------------------------------------------------------------------
function ask(text, type, initial) {
  const dlg = $('dlg'), input = $('dlgInput');
  if (dlg.open) return Promise.resolve(null);
  $('dlgText').textContent = text;
  input.hidden = !type;
  input.type = type || 'text';
  input.value = initial ?? '';
  dlg.returnValue = 'cancel';
  dlg.showModal();
  return new Promise(done => dlg.addEventListener('close',
      () => done(dlg.returnValue === 'ok' ? input.value : null), {once: true}));
}
// Enter must confirm, not press the first (Cancel) button.
$('dlgInput').addEventListener('keydown', e => {
  if (e.key === 'Enter') { e.preventDefault(); $('dlg').close('ok'); }
});

async function unlock() {
  if (pin != null && Date.now() - pinUsed < PIN_IDLE_MS) return true;
  pin = await ask('Enter PIN to operate', 'password');
  pinUsed = Date.now();
  return pin != null;
}

async function write(name, value, opts) {
  const retries = (opts && opts.retries) || 0;
  const silent = Boolean(opts && opts.silent);
  const slot = HMI.tags[name].s, type = slot >> 14;
  const req = new Uint8Array(4 + SIZE[type]), v = new DataView(req.buffer);
  v.setUint16(0, 1, true);
  v.setUint16(2, slot, true);
  if (type === 0) v.setUint8(4, value ? 1 : 0);
  else if (type === 1) v.setInt32(4, Math.round(value), true);
  else if (type === 2) v.setBigInt64(4, BigInt(Math.round(value)), true);
  else v.setFloat32(4, value, true);
  let lastErr = null;
  for (let attempt = 0; attempt <= retries; attempt++) {
    try {
      await checkProgram();            // never write by slot number into a different program
      if (!programOk) throw new Error(noProgram ? 'No program loaded on PLC' : 'PLC program has changed');
      const r = await send(OP.WRITE, req, pin);
      if (r.getUint16(0, true) !== 1) throw new Error('write rejected');
      values[slot] = value;
      pinUsed = Date.now();
      render();
      return;
    } catch (e) {
      lastErr = e;
      if (e.message === 'auth') {
        pin = null;
        break;
      }
      if (attempt < retries) {
        await new Promise(r => setTimeout(r, 150));
      }
    }
  }
  if (!silent && lastErr) {
    await ask(lastErr.message === 'auth' ? 'Wrong PIN (or locked for 10 s).' : 'Write failed: ' + lastErr.message);
  }
}

// Operator action shared by the built-in symbols and an enhanced renderer: asks for the PIN, confirms, writes.
async function operate(action, tag, name, spec) {
  const cur = val(tag);
  if (cur === undefined || !(await unlock())) return;
  let next;
  if (action === 'set') {
    const text = await ask('Setpoint for ' + name, 'text', cur);
    if (text == null || text.trim() === '') return;
    next = Number(text.replace(',', '.'));
    if (!Number.isFinite(next)) return;
    const type = HMI.tags[tag].s >> 14;
    if (type === 1 && (next < -2147483648 || next > 2147483647)) {
      await ask('Value out of range for INT.');
      return;
    }
    if (type === 2 && !Number.isSafeInteger(Math.round(next))) {
      await ask('Value out of range for LONG.');
      return;
    }
    if (type === 3 && !Number.isFinite(Math.fround(next))) {
      await ask('Value out of range for FLOAT.');
      return;
    }
    if (spec && spec.min !== undefined && (next < spec.min || next > spec.max)) {
      await ask(`Value must be between ${spec.min} and ${spec.max}.`);
      return;
    }
  } else {
    next = action === 'selector' && HMI.tags[tag].s >> 14 !== 0 ? (Math.round(cur) + 1) % 3 : cur ? 0 : 1;
    if (await ask(name + ': change ' + tag + ' to ' + next + '?') == null) return;
  }
  await write(tag, next);
}

// Momentary button: attach() wires pointer events on any element; the first press only unlocks.
function momentary(el, tag) {
  let held = false;
  const release = () => {
    if (held) {
      held = false;
      write(tag, 0, {retries: 2});
    }
  };
  el.addEventListener('pointerdown', async e => {
    if (!live()) return;
    // The first press only unlocks: the release would be lost while the dialog is open.
    if (pin == null || Date.now() - pinUsed >= PIN_IDLE_MS) { await unlock(); return; }
    el.setPointerCapture(e.pointerId);
    held = true;
    write(tag, 1, {silent: true});
  });
  el.addEventListener('pointerup', release);
  el.addEventListener('pointercancel', release);
  el.addEventListener('lostpointercapture', release);
  addEventListener('blur', release);
  addEventListener('pagehide', release);
  document.addEventListener('visibilitychange', () => { if (document.hidden) release(); });
}

// Slider: drag along the track; values are sent one at a time while dragging and once more on release.
function slider(el, c) {
  const wb = HMI.bind.find(x => x.k === 'w' && x.id === c.id), inner = $(c.id + 'g');
  const [x0, y0, x1, y1] = c.geo, dx = x1 - x0, dy = y1 - y0;
  let dragging = false, sending = false, latest = null;
  const valueAt = e => {
    const pt = el.ownerSVGElement.createSVGPoint();
    pt.x = e.clientX;
    pt.y = e.clientY;
    const p = pt.matrixTransform(inner.getScreenCTM().inverse());
    const f = Math.min(1, Math.max(0, ((p.x - x0) * dx + (p.y - y0) * dy) / (dx * dx + dy * dy)));
    let v = c.min + f * (c.max - c.min);
    if (c.step > 0) v = Math.min(c.max, Math.max(c.min, c.min + Math.round((v - c.min) / c.step) * c.step));
    return v;
  };
  async function pump() {
    if (sending) return;
    sending = true;
    try {
      while (latest !== null) {
        const v = latest;
        latest = null;
        await write(c.t, v);
        await new Promise(r => setTimeout(r, 100));
      }
    } finally {
      sending = false;
      if (!dragging) { wb.drag = undefined; render(); }
    }
  }
  const move = e => { wb.drag = latest = valueAt(e); render(); pump(); };
  el.addEventListener('pointerdown', async e => {
    if (!live()) return;
    if (pin == null || Date.now() - pinUsed >= PIN_IDLE_MS) { await unlock(); return; }
    el.setPointerCapture(e.pointerId);
    dragging = true;
    move(e);
  });
  el.addEventListener('pointermove', e => { if (dragging) move(e); });
  const end = () => { if (dragging) { dragging = false; pump(); if (!sending) { wb.drag = undefined; render(); } } };
  el.addEventListener('pointerup', end);
  el.addEventListener('pointercancel', end);
  el.addEventListener('lostpointercapture', end);
}

for (const b of HMI.bind.filter(x => x.k === 'ctl')) {
  const el = $(b.id);
  el.classList.add('ctl');
  if (b.a === 'momentary') momentary(el, b.t);
  else if (b.a === 'slider') slider(el, b);
  else el.addEventListener('click', () => operate(b.a, b.t, b.name, b));
}

// ---- screens ----------------------------------------------------------------------------------
function show(i) {
  for (const e of document.querySelectorAll('[data-screen]')) e.classList.toggle('on', e.dataset.screen === i);
}
for (const t of document.querySelectorAll('.tab')) t.addEventListener('click', () => show(t.dataset.screen));
show('0');
setupRange();
render();
poll();
if (HMI.enhanced) enhance();

// ---- enhanced renderer ------------------------------------------------------------------------
// A richer renderer is downloaded from the company server. It is only used when the server answers,
// the bundle carries a valid signature from the key baked into this page, and it starts without
// errors. In every other case the built-in drawing above simply stays.
const listeners = [];
const host = {
  api: 1, model: HMI.model, tags: HMI.tags, root: document.querySelector('main'),
  // lazy: a plain export has neither HMI.enhanced nor HMI_VERIFY
  get cdn() { return HMI.enhanced.url; }, get sha256() { return HMI_VERIFY.sha256; }, get hex() { return HMI_VERIFY.hex; },
  live, val, on, format, severity, operate, momentary,
  rangeMinutes: () => rangeMin,
  history: tag => history[tag] || [],
  onUpdate: fn => { listeners.push(fn); },
};
const baseRender = render;
render = () => { baseRender(); for (const fn of listeners) { try { fn(); } catch (e) { console.error(e); } } };

function compareSemver(a, b) {
  const pa = a.split('.').map(Number), pb = b.split('.').map(Number);
  for (let i = 0; i < 3; i++) {
    if ((pa[i] || 0) !== (pb[i] || 0)) return (pa[i] || 0) - (pb[i] || 0);
  }
  return 0;
}

async function enhance() {
  const E = HMI.enhanced;
  try {
    const manifest = await (await fetch(E.url + '/manifest.json', {
      cache: 'no-cache',
      referrerPolicy: 'no-referrer',
      signal: AbortSignal.timeout(4000)
    })).json();
    if (!/^\d+\.\d+\.\d+$/.test(manifest.version) || !/^[\w.-]+\.js$/.test(manifest.bundle)
        || manifest.api > host.api || compareSemver(manifest.version, MIN_ENHANCED_VERSION) < 0) return;
    const res = await fetch(E.url + '/' + manifest.bundle, {
      referrerPolicy: 'no-referrer',
      signal: AbortSignal.timeout(15000)
    });
    if (!res.ok) return;
    const bytes = new Uint8Array(await res.arrayBuffer());
    if (!HMI_VERIFY.verifyBundle(bytes, manifest.version, manifest.sig, E.key)) {
      console.warn('Enhanced HMI rejected: bad signature');
      return;
    }
    const factory = new Function('HOST', new TextDecoder().decode(bytes));
    document.body.classList.add('enhanced');
    try {
      factory(host);
      render();
      $('conn').title = 'Enhanced display ' + manifest.version;
    } catch (e) {
      console.error('Enhanced HMI failed to start', e);
      document.body.classList.remove('enhanced');
      for (const el of document.querySelectorAll('.enh')) el.remove();
      listeners.length = 0;
    }
  } catch (e) {
    // Offline, blocked or malformed: stay on the built-in display.
  }
}
})();
