'use strict';
// Minimal MaraProt v1 client over POST /api/mara.
(() => {
const OP = {INFO: 0x02, READ: 0x32, WRITE: 0x33};
const POLL_MS = 400, BATCH = 49, PIN_IDLE_MS = 5 * 60000;
const SIZE = [1, 4, 8, 4];          // BOOL, INT, LONG, FLOAT (slot id bits 14..15)
const $ = id => document.getElementById(id);
const values = {};                  // slot id -> number
let seq = 0, online = false, programOk = HMI.crc == null, pin = null, pinUsed = 0;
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
  if (HMI.crc == null) return;
  const info = await send(OP.INFO, []);
  programOk = info.getUint32(12, true) === HMI.crc;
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
    if (programOk) await readAll();
    online = true;
  } catch (e) {
    online = false;
    cycle = 0;
  }
  render();
  setTimeout(poll, online ? POLL_MS : 2000);
}

// ---- display ----------------------------------------------------------------------------------
const live = () => online && programOk;
const val = name => name && live() ? values[HMI.tags[name].s] : undefined;
const on = name => !!val(name);

function severity(name) {           // 2 = alarm, 1 = warning
  const t = HMI.tags[name], a = t && t.a, v = val(name);
  if (!a || v === undefined) return 0;
  if ((a.fault && v !== 0) || v >= a.hh || v <= a.ll) return 2;
  return v >= a.h || v <= a.l ? 1 : 0;
}

function format(name) {
  const t = HMI.tags[name], v = val(name);
  if (v === undefined) return '---';
  if (t.bool || t.s >> 14 === 0) return v ? 'ON' : 'OFF';
  const text = t.s >> 14 === 3 ? v.toFixed(1) : String(v);
  return t.u ? text + ' ' + t.u : text;
}

function render() {
  document.body.classList.toggle('stale', !live());
  $('conn').textContent = online ? 'online' : 'offline';
  const msg = !online ? 'No communication with the PLC.'
      : !programOk ? 'PLC program has changed. Redeploy the HMI from Maraview.' : '';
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
}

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

async function write(name, value) {
  const slot = HMI.tags[name].s, type = slot >> 14;
  const req = new Uint8Array(4 + SIZE[type]), v = new DataView(req.buffer);
  v.setUint16(0, 1, true);
  v.setUint16(2, slot, true);
  if (type === 0) v.setUint8(4, value ? 1 : 0);
  else if (type === 1) v.setInt32(4, Math.round(value), true);
  else if (type === 2) v.setBigInt64(4, BigInt(Math.round(value)), true);
  else v.setFloat32(4, value, true);
  try {
    await checkProgram();            // never write by slot number into a different program
    if (!programOk) throw new Error('PLC program has changed');
    const r = await send(OP.WRITE, req, pin);
    if (r.getUint16(0, true) !== 1) throw new Error('write rejected');
    values[slot] = value;
    pinUsed = Date.now();
    render();
  } catch (e) {
    if (e.message === 'auth') pin = null;
    await ask(e.message === 'auth' ? 'Wrong PIN (or locked for 10 s).' : 'Write failed: ' + e.message);
  }
}

for (const b of HMI.bind.filter(x => x.k === 'ctl')) {
  const el = $(b.id);
  el.classList.add('ctl');
  if (b.a === 'momentary') {
    let held = false;
    const release = () => { if (held) { held = false; write(b.t, 0); } };
    el.addEventListener('pointerdown', async e => {
      if (!live()) return;
      // The first press only unlocks: the release would be lost while the dialog is open.
      if (pin == null || Date.now() - pinUsed >= PIN_IDLE_MS) { await unlock(); return; }
      el.setPointerCapture(e.pointerId);
      held = true;
      write(b.t, 1);
    });
    el.addEventListener('pointerup', release);
    el.addEventListener('pointercancel', release);
    el.addEventListener('lostpointercapture', release);
    addEventListener('blur', release);
    continue;
  }
  el.addEventListener('click', async () => {
    const cur = val(b.t);
    if (cur === undefined || !(await unlock())) return;
    let next;
    if (b.a === 'set') {
      const text = await ask('Setpoint for ' + b.name, 'text', cur);
      if (text == null || text.trim() === '') return;
      next = Number(text.replace(',', '.'));
      if (!Number.isFinite(next)) return;
    } else {
      next = b.a === 'selector' && HMI.tags[b.t].s >> 14 !== 0 ? (Math.round(cur) + 1) % 3 : cur ? 0 : 1;
      if (await ask(b.name + ': change ' + b.t + ' to ' + next + '?') == null) return;
    }
    await write(b.t, next);
  });
}

// ---- screens ----------------------------------------------------------------------------------
function show(i) {
  for (const e of document.querySelectorAll('[data-screen]')) e.classList.toggle('on', e.dataset.screen === i);
}
for (const t of document.querySelectorAll('.tab')) t.addEventListener('click', () => show(t.dataset.screen));
show('0');
render();
poll();
})();
