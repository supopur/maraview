'use strict';
// Maraview enhanced HMI renderer. Runs inside the PLC's web page (function body, argument: HOST).
// It draws the project's symbols from HOST.model and keeps them live; the page keeps pipes, shapes,
// alarms, PIN handling and all PLC communication.
const NS = 'http://www.w3.org/2000/svg';
const COLORS = {run: '#2ecc71', warn: '#f29100', fault: '#e53935', idle: '#8f98a3', liquid: '#4aa3df'};

function h(tag, attrs, ...kids) {
  const e = document.createElementNS(NS, tag);
  for (const [k, v] of Object.entries(attrs || {})) if (v != null && v !== false) e.setAttribute(k, v);
  for (const c of kids.flat()) if (c != null) e.append(c.nodeType ? c : document.createTextNode(c));
  return e;
}
const num = (v, d) => { const n = parseFloat(v); return Number.isFinite(n) ? n : d; };
const clamp = (v, lo, hi) => Math.min(hi, Math.max(lo, v));
let uid = 0;

// ---- style and shared definitions ----------------------------------------------------------------
document.head.append(Object.assign(document.createElement('style'), {className: 'enh', textContent: `
.enh-sym .body{fill:url(#enh-body);stroke:#59626b;stroke-width:1.2}
.enh-sym .cyl{fill:url(#enh-cyl);stroke:#59626b;stroke-width:1.2}
.enh-sym .metal{fill:url(#enh-body);stroke:#59626b;stroke-width:1}
.enh-sym .line{fill:none;stroke:#3d444b;stroke-width:1.6;stroke-linecap:round;stroke-linejoin:round}
.enh-sym .thin{fill:none;stroke:#59626b;stroke-width:1}
.enh-sym .ink{fill:#3d444b}
.enh-sym .tint{fill:none;pointer-events:none}
.enh-sym.active .tint{fill:${COLORS.run};opacity:.45}
.enh-sym.warn .tint{fill:${COLORS.warn};opacity:.6}
.enh-sym.fault .tint{fill:${COLORS.fault};opacity:.65;animation:enh-blink 1s steps(1) infinite}
.enh-sym.fault .outline,.enh-sym.fault .body,.enh-sym.fault .cyl{stroke:${COLORS.fault}}
.enh-sym.warn .outline{stroke:${COLORS.warn};stroke-width:2.5}
.enh-sym.fault .outline{stroke:${COLORS.fault};stroke-width:2.5}
.enh-sym.warn .halo{stroke:${COLORS.warn};stroke-width:2.2}
.enh-sym.fault .halo{stroke:${COLORS.fault};stroke-width:2.2;animation:enh-blink 1s steps(1) infinite}
.enh-sym.nodata{opacity:.5}
.enh-sym .spin{transform-box:fill-box;transform-origin:center;animation:enh-spin 1.2s linear infinite;animation-play-state:paused}
.enh-sym.active .spin{animation-play-state:running}
.enh-sym .flame{fill:#ff9800;opacity:0}
.enh-sym.active .flame{opacity:1;animation:enh-flame .6s ease-in-out infinite alternate;transform-box:fill-box;transform-origin:50% 100%}
.enh-sym .belt{stroke-dasharray:6 6;animation:enh-belt .6s linear infinite;animation-play-state:paused}
.enh-sym.active .belt{animation-play-state:running}
.enh-sym .libsym text{fill:inherit}
.enh-sym .lbl{fill:#2e3338;font-size:11px;text-anchor:middle;pointer-events:none}
.enh-sym .val{fill:#2e3338;font-size:12px;font-weight:700;text-anchor:middle;pointer-events:none}
.enh-sym.warn .val{fill:#9a5b00}
.enh-sym.fault .val{fill:#b71c1c}
.dark .enh-sym .lbl,.dark .enh-sym .val{fill:#e6e8ea}
.enh-sym .lcd{fill:#1b2631;stroke:#0d141b;stroke-width:1.5}
.enh-sym.set .lcd{stroke:#5499c7;stroke-width:2}
.enh-sym .digits{fill:#2ecc71;font:700 14px ui-monospace,Menlo,Consolas,monospace;text-anchor:middle;dominant-baseline:central;pointer-events:none}
.enh-sym.set .digits{fill:#aed6f1}
.enh-sym.warn .digits{fill:${COLORS.warn}}
.enh-sym.fault .digits{fill:#ff6b6b}
.enh-sym .scale{fill:#8ea2b5;font-size:8px}
.enh-sym .closed .body{fill:#7d868f}
.enh-ctl{cursor:pointer;touch-action:none}
.enh-ctl:hover .outline,.enh-ctl:hover .body{stroke:#1f4e79;stroke-width:2.4}
.enh-sym .knob{transition:transform .15s}
@keyframes enh-spin{to{transform:rotate(360deg)}}
@keyframes enh-blink{50%{opacity:.35}}
@keyframes enh-flame{from{transform:scale(.85)}to{transform:scale(1.1)}}
@keyframes enh-belt{to{stroke-dashoffset:-12}}
`}));
const defs = h('svg', {width: 0, height: 0, style: 'position:absolute', class: 'enh'}, h('defs', {},
  h('linearGradient', {id: 'enh-body', x1: 0, y1: 0, x2: 0, y2: 1},
    h('stop', {offset: 0, 'stop-color': '#f1f3f5'}), h('stop', {offset: 1, 'stop-color': '#aab2ba'})),
  h('linearGradient', {id: 'enh-cyl', x1: 0, y1: 0, x2: 1, y2: 0},
    h('stop', {offset: 0, 'stop-color': '#aab2ba'}), h('stop', {offset: .3, 'stop-color': '#f4f6f8'}),
    h('stop', {offset: .7, 'stop-color': '#d3d8dd'}), h('stop', {offset: 1, 'stop-color': '#8d969f'})),
  h('radialGradient', {id: 'enh-dome', cx: .35, cy: .3, r: .8},
    h('stop', {offset: 0, 'stop-color': '#fff', 'stop-opacity': .9}), h('stop', {offset: 1, 'stop-color': '#fff', 'stop-opacity': 0})),
  h('filter', {id: 'enh-glow', x: '-60%', y: '-60%', width: '220%', height: '220%'},
    h('feGaussianBlur', {stdDeviation: 3, result: 'b'}), h('feMerge', {}, h('feMergeNode', {in: 'b'}), h('feMergeNode', {in: 'SourceGraphic'})))));
document.body.append(defs);

// ---- helpers -------------------------------------------------------------------------------------
const T = sym => sym.tags || {};
const tagOn = name => !!name && HOST.on(name);
const range = sym => {
  const p = sym.props || {};
  const min = num(p.Min ?? p.rangeMin, 0), max = num(p.Max ?? p.rangeMax, 100);
  return [min, max <= min ? min + 100 : max];
};
const ratio = (sym, tag) => {
  const v = tag ? HOST.val(tag) : undefined, [min, max] = range(sym);
  return v === undefined ? 0 : clamp((v - min) / (max - min), 0, 1);
};
const initials = type => type.replace(/([a-z])([A-Z])/g, '$1 $2').split(' ').map(w => w[0]).join('').slice(0, 3);
const shape = (w, d, cls) => [h('path', {d, class: cls || 'body'}), h('path', {d, class: 'tint'})];

function classify(t) {
  if (/(^|[a-z])Pump$/.test(t) && t !== 'HeatPump') return 'pump';
  if (/Fan$/.test(t) || t === 'AirBlower') return 'fan';
  if (/Compressor$/.test(t)) return 'compressor';
  if (/Valve$/.test(t) || t === 'Damper') return 'valve';
  if (/(Tank|Silo|Basin|Vessel|Hopper|Clarifier|Digester|Thickener|Receiver)$/.test(t) || t === 'Reactor') return 'tank';
  if (/Sensor$/.test(t) || /[Mm]eter$/.test(t) || /Transmitter$/.test(t) || ['RoomThermostat', 'LevelSwitch', 'OrificePlate', 'VenturiTube'].includes(t)) return 'sensor';
  return t;
}

// ---- equipment renderers: (sym) => {nodes, update?} --------------------------------------------------
const R = {};

R.pump = sym => {
  const w = sym.w, hh = sym.h, r = Math.min(w, hh) / 2 - 2, cx = w / 2, cy = hh / 2 + 1;
  const blades = [0, 1, 2, 3, 4].map(i => h('path', {class: 'line', d: `M${cx},${cy}Q${cx + r * .6},${cy - r * .1} ${cx + r * .62},${cy - r * .55}`,
    transform: `rotate(${i * 72} ${cx} ${cy})`}));
  return {nodes: [
    h('rect', {class: 'metal', x: cx - r * .9, y: cy + r * .75, width: r * 1.8, height: Math.max(3, r * .22), rx: 1}),
    h('rect', {class: 'metal', x: cx, y: cy - r - 1, width: r * 1.05, height: r * .5}),
    ...shape(w, circle(cx, cy, r), 'body outline'),
    h('g', {class: 'spin'}, blades, h('circle', {class: 'ink', cx, cy, r: r * .12}))]};
};
R.fan = sym => {
  const w = sym.w, hh = sym.h, r = Math.min(w, hh) / 2 - 2, cx = w / 2, cy = hh / 2;
  const blades = [0, 90, 180, 270].map(a => h('ellipse', {class: 'body', cx: cx + r * .42, cy, rx: r * .42, ry: r * .17, transform: `rotate(${a} ${cx} ${cy})`}));
  return {nodes: [...shape(w, circle(cx, cy, r), 'thin outline'), h('g', {class: 'spin'}, blades), h('circle', {class: 'ink', cx, cy, r: r * .12})]};
};
R.compressor = sym => {
  const w = sym.w, hh = sym.h, cx = w / 2, cy = hh / 2, r = Math.min(w, hh) / 2 - 2;
  return {nodes: [...shape(w, circle(cx, cy, r), 'body outline'),
    h('path', {class: 'line', d: `M${cx - r * .6},${cy - r * .55}L${cx + r * .7},${cy - r * .2}M${cx - r * .6},${cy + r * .55}L${cx + r * .7},${cy + r * .2}`}),
    h('g', {class: 'spin'}, h('path', {class: 'line', d: `M${cx - r * .25},${cy}H${cx + r * .25}M${cx},${cy - r * .25}V${cy + r * .25}`}))]};
};

R.valve = sym => {
  const w = sym.w, hh = sym.h, type = sym.type, top = hh * .38, cx = w / 2;
  const nodes = [];
  const closedKnown = T(sym).open || T(sym).closed;
  if (type !== 'CheckValve' && type !== 'ExpansionValve') {
    const head = hh * .22;
    nodes.push(h('path', {class: 'line', d: `M${cx},${(top + hh) / 2}V${head}`}));
    if (/^Solenoid|Zone/.test(type)) nodes.push(h('rect', {class: 'metal', x: cx - w * .2, y: 1, width: w * .4, height: head, rx: 2}),
      h('path', {class: 'thin', d: `M${cx - w * .12},${head * .35}H${cx + w * .12}M${cx - w * .12},${head * .7}H${cx + w * .12}`}));
    else if (/^Motor|^Electric/.test(type)) nodes.push(h('circle', {class: 'metal', cx, cy: head / 2 + 1, r: head / 2 + 1}), h('text', {class: 'ink', x: cx, y: head / 2 + 4, 'font-size': head * .7, 'text-anchor': 'middle'}, 'M'));
    else if (/^Pneumatic|^Diaphragm|^Control|^TwoWay|^ThreeWay/.test(type)) nodes.push(h('path', {class: 'metal', d: `M${cx - w * .25},${head}A${w * .25} ${head} 0 0 1 ${cx + w * .25},${head}Z`}));
    else if (type === 'SafetyReliefValve') nodes.push(h('path', {class: 'line', d: `M${cx - w * .12},${head}l${w * .24},-${head * .25}l-${w * .24},-${head * .25}l${w * .24},-${head * .25}`}));
    else nodes.push(h('path', {class: 'line', d: `M${cx - w * .22},${head}H${cx + w * .22}`}));
  }
  const d = `M0,${top}L${w},${hh}L${w},${top}L0,${hh}Z`;
  nodes.push(h('path', {class: 'body outline', d}), h('path', {class: 'tint', d}));
  if (type === 'CheckValve') nodes.push(h('path', {class: 'line', d: `M${w * .35},${top + (hh - top) * .2}V${hh - (hh - top) * .2}L${w * .65},${(top + hh) / 2}Z`}));
  const closed = () => closedKnown && !(T(sym).open ? tagOn(T(sym).open) : !tagOn(T(sym).closed));
  return {nodes, update: g => g.classList.toggle('closed', closed())};
};

R.tank = sym => {
  const w = sym.w, hh = sym.h, type = sym.type, id = 'enh-clip' + uid++, level = T(sym).level || T(sym).value;
  let d;
  const e = Math.min(hh * .07, w * .22);
  if (/Spherical/.test(type)) d = circle(w / 2, hh / 2, Math.min(w, hh) / 2 - 1);
  else if (/Horizontal|Digester/.test(type) && w > hh) d = `M${hh / 2},1H${w - hh / 2}A${hh / 2 - 1} ${hh / 2 - 1} 0 0 1 ${w - hh / 2},${hh - 1}H${hh / 2}A${hh / 2 - 1} ${hh / 2 - 1} 0 0 1 ${hh / 2},1Z`;
  else if (/Silo|Hopper|ConeBottom|Clarifier|Thickener/.test(type)) { const cut = hh * .72; d = `M1,${e}A${w / 2 - 1} ${e} 0 0 1 ${w - 1},${e}V${cut}L${w * .58},${hh - 1}H${w * .42}L1,${cut}Z`; }
  else if (/Basin|Digester$/.test(type)) d = `M1,1V${hh - 1}H${w - 1}V1`;
  else d = `M1,${e}A${w / 2 - 1} ${e} 0 0 1 ${w - 1},${e}V${hh - e}A${w / 2 - 1} ${e} 0 0 1 1,${hh - e}Z`;
  const closedPath = /Basin$/.test(type) ? d + 'Z' : d;
  const fill = h('rect', {x: 0, y: hh, width: w, height: 0, fill: COLORS.liquid, opacity: .85});
  const surface = h('rect', {x: 0, y: hh, width: w, height: 2, fill: '#fff', opacity: .5});
  const pct = h('text', {class: 'ink', x: w / 2, y: hh / 2 + 4, 'text-anchor': 'middle', 'font-size': Math.max(9, Math.min(14, w * .22)), 'font-weight': 700, 'pointer-events': 'none'});
  const nodes = [
    h('clipPath', {id}, h('path', {d: closedPath})),
    h('path', {d: closedPath, fill: '#e4e9ee'}),
    h('g', {'clip-path': `url(#${id})`}, fill, surface),
    h('path', {d: closedPath, fill: 'url(#enh-cyl)', opacity: .35, 'pointer-events': 'none'}),
    h('path', {d, class: 'line outline'}),
    pct];
  for (const f of [.25, .5, .75]) nodes.push(h('path', {class: 'thin', d: `M${w - 1},${hh * (1 - f)}h-${f === .5 ? 7 : 4}`, 'pointer-events': 'none'}));
  if (type === 'Reactor' || /Agitator|Mixer/.test(type)) nodes.push(h('path', {class: 'line', d: `M${w / 2},0V${hh * .75}M${w * .3},${hh * .75}H${w * .7}`}));
  return {nodes, update() {
    const f = level ? ratio(sym, level) : 0, v = level ? HOST.val(level) : undefined, height = f * (hh - 2);
    fill.setAttribute('y', hh - 1 - height); fill.setAttribute('height', height);
    surface.setAttribute('y', hh - 1 - height); surface.setAttribute('opacity', f > 0 ? .5 : 0);
    pct.textContent = v === undefined ? '' : Math.round(f * 100) + '%';
  }};
};

const ISA = {TempSensor: 'TT', OutdoorTempSensor: 'TT', RoomThermostat: 'TT', PressureSensor: 'PT', DiffPressureSensor: 'PDT',
  HumiditySensor: 'MT', Co2Sensor: 'AT', LevelSwitch: 'LS', ProximitySensor: 'ZS', Rotameter: 'FI', OrificePlate: 'FE', VenturiTube: 'FE'};
R.sensor = sym => {
  const w = sym.w, hh = sym.h, cx = w / 2, cy = hh / 2, r = Math.min(w, hh) / 2 - 2, tag = T(sym).value;
  const letters = ISA[sym.type] || (/[Mm]eter$/.test(sym.type) ? 'FT' : initials(sym.type));
  const nodes = [...shape(w, circle(cx, cy, r), 'body outline'), h('circle', {class: 'thin', cx, cy, r: r * .8}), h('circle', {fill: 'url(#enh-dome)', cx, cy, r: r * .8, 'pointer-events': 'none'})];
  if (sym.type === 'PressureSensor' || sym.type === 'DiffPressureSensor') {
    const needle = h('path', {class: 'line', d: `M${cx},${cy}L${cx - r * .55},${cy}`, style: 'stroke:#c62828;stroke-width:2'});
    nodes.push(needle, h('circle', {class: 'ink', cx, cy, r: 2}), h('text', {class: 'ink', x: cx, y: cy + r * .62, 'text-anchor': 'middle', 'font-size': Math.max(7, r * .4)}, letters));
    return {nodes, update: () => needle.setAttribute('transform', `rotate(${-45 + ratio(sym, tag) * 270} ${cx} ${cy})`)};
  }
  nodes.push(h('text', {class: 'ink', x: cx, y: cy + r * .18, 'text-anchor': 'middle', 'font-size': Math.max(8, r * .7), 'font-weight': 700}, letters));
  return {nodes};
};

R.ElectricMotor = sym => {
  const cx = sym.w / 2, cy = sym.h / 2, r = Math.min(sym.w, sym.h) / 2 - 2;
  return {nodes: [h('rect', {class: 'metal', x: cx - r * .8, y: cy + r * .8, width: r * 1.6, height: 3}), ...shape(sym.w, circle(cx, cy, r), 'body outline'),
    h('g', {class: 'spin'}, h('path', {class: 'thin', d: `M${cx},${cy - r * .8}V${cy + r * .8}`, 'stroke-dasharray': '3 3'})),
    h('text', {class: 'ink', x: cx, y: cy + r * .3, 'text-anchor': 'middle', 'font-size': r, 'font-weight': 700}, 'M')]};
};
const breaker = sym => {
  const w = sym.w, hh = sym.h, cx = w / 2, blade = h('path', {class: 'line', style: 'stroke-width:2.4'});
  const closedTag = T(sym).closed || T(sym).value;
  return {nodes: [h('circle', {class: 'ink', cx, cy: hh * .22, r: 2.5}), h('circle', {class: 'ink', cx, cy: hh * .78, r: 2.5}),
      h('path', {class: 'line', d: `M${cx},0V${hh * .22}M${cx},${hh * .78}V${hh}`}), blade,
      sym.type === 'Contactor' ? h('rect', {class: 'thin', x: cx + w * .15, y: hh * .3, width: w * .3, height: hh * .4}) : null],
    update() { const closed = tagOn(closedTag); blade.setAttribute('d', closed ? `M${cx},${hh * .22}V${hh * .78}` : `M${cx},${hh * .22}L${cx + w * .3},${hh * .72}`); }};
};
R.CircuitBreaker = breaker; R.Contactor = breaker;
R.Fuse = sym => ({nodes: [h('path', {class: 'line', d: `M${sym.w / 2},0V${sym.h}`}), h('rect', {class: 'body outline', x: sym.w * .25, y: sym.h * .25, width: sym.w * .5, height: sym.h * .5, rx: 2})]});
R.OverloadRelay = R.Fuse;
R.VfdDrive = sym => {
  const w = sym.w, hh = sym.h, y = hh * .45;
  return {nodes: [...shape(w, `M2,2H${w - 2}V${hh - 2}H2Z`, 'body outline'),
    h('path', {class: 'line', d: `M${w * .2},${y}q${w * .15},-${hh * .3} ${w * .3},0t${w * .3},0`}),
    h('text', {class: 'ink', x: w / 2, y: hh * .82, 'text-anchor': 'middle', 'font-size': Math.max(8, hh * .16), 'font-weight': 700}, 'VFD')]};
};
R.Transformer = sym => {
  const w = sym.w, hh = sym.h, r = Math.min(w / 2, hh / 3);
  return {nodes: [h('circle', {class: 'thin', cx: w / 2, cy: hh / 2 - r * .55, r}), h('circle', {class: 'thin', cx: w / 2, cy: hh / 2 + r * .55, r})]};
};
for (const v of ['PowerSource400V', 'PowerSource230V', 'PowerSource24V']) {
  R[v] = sym => {
    const cx = sym.w / 2, cy = sym.h / 2, r = Math.min(sym.w, sym.h) / 2 - 2;
    return {nodes: [...shape(sym.w, circle(cx, cy, r), 'body outline'),
      h('path', {class: 'line', d: `M${cx - r * .5},${cy}q${r * .25},-${r * .5} ${r * .5},0t${r * .5},0`}),
      h('text', {class: 'ink', x: cx, y: cy + r * .7, 'text-anchor': 'middle', 'font-size': Math.max(7, r * .35)}, v.slice(11))]};
  };
}

R.Boiler = sym => {
  const w = sym.w, hh = sym.h, cx = w / 2;
  return {nodes: [...shape(w, `M3,${hh * .08}H${w - 3}V${hh - 3}H3Z`, 'body outline'),
    h('path', {class: 'flame', d: `M${cx},${hh * .35}c${w * .22},${hh * .15} ${w * .2},${hh * .32} 0,${hh * .42}c-${w * .2},-${hh * .1} -${w * .22},-${hh * .27} 0,-${hh * .42}Z`}),
    h('path', {class: 'thin', d: `M${w * .2},${hh * .8}H${w * .8}`})]};
};
for (const v of ['GasBoiler', 'ElectricBoiler', 'BiomassBoiler', 'Burner']) R[v] = R.Boiler;
const exchanger = sym => {
  const w = sym.w, hh = sym.h; let lines = '';
  for (let x = w * .15; x < w * .9; x += w * .1) lines += `M${x},${hh * .1}L${x + w * .06},${hh * .9}`;
  return {nodes: [...shape(w, `M2,2H${w - 2}V${hh - 2}H2Z`, 'body outline'), h('path', {class: 'thin', d: lines})]};
};
for (const v of ['PlateHeatExchanger', 'ShellAndTubeHeatExchanger', 'CoilHeatExchanger', 'HeatRecovery']) R[v] = exchanger;
const coil = sym => {
  const w = sym.w, hh = sym.h, rows = 5, step = hh * .6 / rows;
  let d = `M2,${hh * .2}`;
  for (let i = 0; i < rows; i++) d += `H${i % 2 ? 2 : w - 2}V${hh * .2 + step * (i + 1)}`;
  return {nodes: [...shape(w, `M2,2H${w - 2}V${hh - 2}H2Z`, 'body outline'), h('path', {class: 'line', d})]};
};
for (const v of ['HeatingCoil', 'CoolingCoil', 'HeaterCoil']) R[v] = coil;
R.Radiator = sym => {
  const w = sym.w, hh = sym.h; let d = '';
  for (let x = w * .1; x < w * .95; x += w * .12) d += `M${x},${hh * .1}V${hh * .9}`;
  return {nodes: [...shape(w, `M2,${hh * .1}H${w - 2}V${hh * .9}H2Z`, 'body outline'), h('path', {class: 'thin', d})]};
};
R.ConveyorBelt = sym => {
  const w = sym.w, hh = sym.h, r = hh * .35;
  return {nodes: [...shape(w, `M${r},${hh * .2}H${w - r}A${r} ${r} 0 0 1 ${w - r},${hh * .9}H${r}A${r} ${r} 0 0 1 ${r},${hh * .2}Z`, 'body outline'),
    h('path', {class: 'line belt', d: `M${r},${hh * .55}H${w - r}`})]};
};

for (const v of ['TeeFitting', 'ElbowFitting', 'ReducerFitting', 'FlangeFitting', 'Coupling']) {
  R[v] = sym => ({nodes: [h('circle', {class: 'ink', cx: sym.w / 2, cy: sym.h / 2, r: Math.max(3, Math.min(sym.w, sym.h) / 5)})]});
}
for (const v of ['Inlet', 'Outlet']) {
  R[v] = sym => ({nodes: [h('path', {class: 'body outline', d: `M2,${sym.h * .2}L${sym.w - 2},${sym.h / 2}L2,${sym.h * .8}Z`}), h('text', {class: 'ink', x: sym.w / 2, y: sym.h - 1, 'font-size': 8, 'text-anchor': 'middle'}, v.toUpperCase())]});
}

// anything without a dedicated drawing: a metal box with the type's initials
R.generic = sym => {
  const w = sym.w, hh = sym.h;
  return {nodes: [...shape(w, `M3,2H${w - 3}Q${w - 1},2 ${w - 1},4V${hh - 4}Q${w - 1},${hh - 2} ${w - 3},${hh - 2}H3Q1,${hh - 2} 1,${hh - 4}V4Q1,2 3,2Z`, 'body outline'),
    h('text', {class: 'ink', x: w / 2, y: hh / 2 + 4, 'text-anchor': 'middle', 'font-size': clamp(w / 5, 9, 15), 'font-weight': 700, 'pointer-events': 'none'}, initials(sym.type))]};
};

// ---- operator controls and indicators ------------------------------------------------------------------
const W = {};
const lit = sym => { const c = (sym.props || {}).Color; return /^#[0-9a-f]{6}$/i.test(c || '') ? c : COLORS.run; };

W.PushButton = sym => {
  const cx = sym.w / 2, cy = sym.h / 2, r = Math.min(sym.w, sym.h) / 2 - 2, cap = h('circle', {cx, cy, r: r * .72, fill: '#3a8f5c', stroke: '#1d4d31', 'stroke-width': 1.4});
  const text = h('text', {class: 'ink', x: cx, y: cy + 3, 'text-anchor': 'middle', 'font-size': Math.max(7, r * .4), 'font-weight': 700, fill: '#fff', 'pointer-events': 'none', style: 'fill:#fff'});
  return {nodes: [h('circle', {class: 'body outline', cx, cy, r}), cap, h('circle', {fill: 'url(#enh-dome)', cx, cy, r: r * .72, 'pointer-events': 'none'}), text],
    update() {
      const on = tagOn(T(sym).value), v = T(sym).value ? HOST.val(T(sym).value) : undefined;
      cap.setAttribute('fill', on ? lit(sym) : shade(lit(sym), .55));
      cap.setAttribute('r', r * (on ? .66 : .72));
      cap.setAttribute('filter', on ? 'url(#enh-glow)' : '');
      text.textContent = v === undefined ? '' : on ? 'ON' : 'OFF';
    }};
};
W.PilotLamp = sym => {
  const cx = sym.w / 2, cy = sym.h / 2, r = Math.min(sym.w, sym.h) / 2 - 2, bulb = h('circle', {cx, cy, r: r * .74, stroke: '#4a5058', 'stroke-width': 1});
  return {nodes: [h('circle', {class: 'body outline', cx, cy, r}), bulb, h('circle', {fill: 'url(#enh-dome)', cx, cy, r: r * .74, 'pointer-events': 'none'})],
    update() {
      const on = tagOn(T(sym).value);
      bulb.setAttribute('fill', on ? lit(sym) : shade(lit(sym), .35));
      bulb.setAttribute('filter', on ? 'url(#enh-glow)' : '');
    }};
};
W.SelectorSwitch = sym => {
  const cx = sym.w / 2, cy = sym.h / 2, r = Math.min(sym.w, sym.h) / 2 - 2, tag = T(sym).value;
  const lever = h('g', {class: 'knob'}, h('rect', {x: cx - r * .13, y: cy - r * .78, width: r * .26, height: r * 1.15, rx: r * .13, fill: '#2e3338'}));
  const text = h('text', {class: 'ink', x: cx, y: cy + r * .62, 'text-anchor': 'middle', 'font-size': Math.max(7, r * .3), 'font-weight': 700, 'pointer-events': 'none'});
  const marks = [-45, 0, 45].map(a => h('path', {class: 'thin', d: `M${cx},${cy - r}v-3`, transform: `rotate(${a} ${cx} ${cy})`}));
  return {nodes: [h('circle', {class: 'body outline', cx, cy, r}), h('circle', {class: 'cyl', cx, cy, r: r * .62}), lever, marks, text],
    update() {
      const v = tag ? HOST.val(tag) : undefined, bool = tag && HOST.tags[tag].s >> 14 === 0;
      const pos = v === undefined ? 0 : bool ? (v ? 1 : -1) : clamp(Math.round(v), 0, 2) - 1;
      lever.style.transform = `rotate(${pos * 45}deg)`; lever.style.transformOrigin = `${cx}px ${cy}px`;
      text.textContent = v === undefined ? '' : bool ? (v ? 'ON' : 'OFF') : String(Math.round(v));
    }};
};
W.EStopMushroom = sym => {
  const cx = sym.w / 2, cy = sym.h / 2, r = Math.min(sym.w, sym.h) / 2 - 1, cap = h('circle', {cx, cy, r: r * .7, fill: '#d32f2f', stroke: '#7f1010', 'stroke-width': 1.5});
  return {nodes: [h('circle', {cx, cy, r, fill: '#f2c200', stroke: '#8a6d00', 'stroke-width': 1.4}), cap, h('circle', {fill: 'url(#enh-dome)', cx, cy, r: r * .7, 'pointer-events': 'none'})],
    update() { const on = tagOn(T(sym).value); cap.setAttribute('fill', on ? '#7f1010' : '#d32f2f'); cap.setAttribute('r', r * (on ? .6 : .7)); }};
};
const lcd = (sym, editable) => {
  const w = sym.w, hh = sym.h, text = h('text', {class: 'digits', x: w / 2, y: hh / 2, style: `font-size:${clamp(hh * .45, 9, 20)}px`}), tag = T(sym).value;
  return {nodes: [h('rect', {class: 'lcd', x: 1, y: 1, width: w - 2, height: hh - 2, rx: 3}), text],
    editable, update() { text.textContent = tag ? HOST.format(tag) : '---'; }};
};
W.NumericReadout = sym => lcd(sym, false);
W.NumericSetpoint = sym => lcd(sym, true);
W.BarGraph = sym => {
  const w = sym.w, hh = sym.h, tag = T(sym).value, bar = h('rect', {x: 4, y: hh - 4, width: w - 8, height: 0, fill: '#3b8fd0'});
  const text = h('text', {class: 'digits', x: w / 2, y: hh / 2, style: `font-size:${clamp(w * .24, 8, 13)}px;fill:#fff;paint-order:stroke;stroke:#0d141b;stroke-width:3px`});
  const ticks = [0, .25, .5, .75, 1].map(f => h('path', {d: `M${w - 7},${hh - 4 - f * (hh - 8)}h5`, stroke: '#8ea2b5', 'stroke-width': 1}));
  return {nodes: [h('rect', {class: 'lcd', x: 1, y: 1, width: w - 2, height: hh - 2, rx: 3}), bar, ticks, text],
    update() { const hgt = ratio(sym, tag) * (hh - 8); bar.setAttribute('y', hh - 4 - hgt); bar.setAttribute('height', hgt); text.textContent = tag ? HOST.format(tag) : '---'; }};
};
W.TrendChart = sym => {
  const w = sym.w, hh = sym.h, tag = T(sym).value, line = h('path', {fill: 'none', stroke: '#2ecc71', 'stroke-width': 1.5, 'stroke-linejoin': 'round'});
  const [min, max] = range(sym), rangeText = h('text', {class: 'scale', x: w - 4, y: hh - 4, 'text-anchor': 'end'});
  const val = h('text', {class: 'digits', x: w - 6, y: 12, style: 'font-size:11px;text-anchor:end'});
  const grid = [.25, .5, .75].map(f => h('path', {d: `M2,${hh * f}H${w - 2}`, stroke: '#2e353e', 'stroke-width': 1}));
  const COLS = 150;
  return {nodes: [h('rect', {class: 'lcd', x: 1, y: 1, width: w - 2, height: hh - 2, rx: 3}), grid, line,
      h('text', {class: 'scale', x: 4, y: 11}, String(max)), h('text', {class: 'scale', x: 4, y: hh - 4}, String(min)), rangeText, val],
    update() {
      const data = tag ? HOST.history(tag) : [], mins = HOST.rangeMinutes(), span = mins * 60000, start = Date.now() - span;
      const y = v => hh - 4 - clamp((v - min) / (max - min), 0, 1) * (hh - 8), step = (w - 8) / COLS;
      let d = '', col = null, lo, hi, last, prev = -Infinity;
      const flush = () => { if (col === null) return; const x = 4 + col * step; d += `${d && !d.endsWith(' ') ? 'L' : 'M'}${x},${y(lo)}L${x},${y(hi)}L${x},${y(last)}`; col = null; };
      let i = data.length;
      while (i > 0 && data[i - 1][0] >= start) i--;
      for (; i < data.length; i++) {
        const [t, v] = data[i], c = Math.min(COLS, Math.floor((t - start) / span * COLS)), gap = t - prev > 5000;
        if (gap || c !== col) flush();
        if (gap && d) d += ' ';
        if (col === null) { col = c; lo = hi = v; }
        lo = Math.min(lo, v); hi = Math.max(hi, v); last = v; prev = t;
      }
      flush();
      line.setAttribute('d', d);
      rangeText.textContent = mins < 60 ? mins + ' min' : mins / 60 + ' h';
      val.textContent = tag ? HOST.format(tag) : '---';
    }};
};

function shade(hex, f) {
  const n = parseInt(hex.slice(1), 16);
  return '#' + [n >> 16, (n >> 8) & 255, n & 255].map(c => Math.round(c * f).toString(16).padStart(2, '0')).join('');
}
function circle(cx, cy, r) { return `M${cx - r},${cy}a${r},${r} 0 1 0 ${2 * r},0a${r},${r} 0 1 0 -${2 * r},0Z`; }

// ---- symbol library (generated from the desktop's Java renderers) ----------------------------------
// LIB_INDEX maps a symbol type to its file and SHA-256. It is filled in by build.sh, so the bundle's
// signature also covers every library file: a file that does not match its hash is never used.
const LIB_INDEX = /*LIB_INDEX*/{};
const libCache = new Map();
function loadLib(type) {
  const entry = LIB_INDEX[type];
  if (!entry) return Promise.resolve(null);
  if (!libCache.has(type)) {
    libCache.set(type, (async () => {
      try {
        const res = await fetch(HOST.cdn + '/symbols/' + entry.f, {signal: AbortSignal.timeout(10000)});
        if (!res.ok) return null;
        const bytes = new Uint8Array(await res.arrayBuffer());
        if (HOST.hex(HOST.sha256(bytes)) !== entry.h) return null;
        return JSON.parse(new TextDecoder().decode(bytes));
      } catch (e) {
        return null;
      }
    })());
  }
  return libCache.get(type);
}

const animated = new Set();
setInterval(() => animated.forEach(fn => fn()), 100);

// Draws one symbol from its library file. `fallback` (the hand-drawn symbol) is used if the file is unavailable.
function libSymbol(sym, fallback) {
  const wrap = h('g', {class: 'libsym'});
  const halo = h('rect', {class: 'halo', x: -2, y: -2, width: sym.w + 4, height: sym.h + 4, rx: 2, fill: 'none', 'pointer-events': 'none'});
  const inner = h('g', {}, wrap, halo);
  const roles = sym.roles || {};
  const instance = ++uid;
  let lib = null, shown = null, failed = false;

  const tagOf = dim => dim.roles.map(r => roles[r]).find(Boolean);
  const pct = v => { const [min, max] = range(sym); return (v - min) / (max - min) * 100; };
  const defaultIndex = d => d.discrete ? clamp(Math.round(d.default ?? 0), 0, d.steps - 1)
      : clamp(Math.round((d.default ?? 0) / 100 * (d.steps - 1)), 0, d.steps - 1);

  function choose() {
    let bound = false;
    const parts = lib.dims.map(d => {
      const tag = tagOf(d), v = tag ? HOST.val(tag) : undefined;
      if (tag) bound = true;
      if (v === undefined) return defaultIndex(d);
      if (d.discrete) return d.steps === 2 ? (v !== 0 ? 1 : 0) : clamp(Math.round(v), 0, d.steps - 1);
      return clamp(Math.round(pct(v) / 100 * (d.steps - 1)), 0, d.steps - 1);
    });
    let key = bound ? parts.join(',') : 'unbound';
    if (lib.frames && lib.variants[key + '@1']) {
      const speed = roles.Speed ? HOST.val(roles.Speed) : undefined;
      const rate = speed === undefined ? 1 : Math.max(.25, speed / 100);
      const frame = Math.floor(((Date.now() * rate) % lib.period) / lib.period * lib.frames);
      if (frame) key += '@' + frame;
    }
    return lib.variants[key] ? key : 'unbound';
  }

  function texts() {
    for (const el of wrap.querySelectorAll('text[data-dyn]')) {
      const dim = lib.dims.find(d => d.name === el.dataset.dyn) || lib.dims[0];
      const tag = dim && tagOf(dim), v = tag ? HOST.val(tag) : undefined;
      el.textContent = v === undefined ? '---' : dim.discrete || dim.name === 'value' ? HOST.format(tag) : Math.round(pct(v)) + '%';
      // The library text was laid out for another string: keep its centre where it was.
      if (el.dataset.x === undefined) el.dataset.x = el.getAttribute('x');
      const original = Number(el.dataset.n) || el.textContent.length, width = el.getComputedTextLength();
      const x0 = Number(el.dataset.x), oldW = width * original / Math.max(1, el.textContent.length);
      // text that was centred in the symbol stays centred; anything else keeps its left edge
      const centred = Math.abs(x0 + oldW / 2 - lib.w / 2) < lib.w * .08;
      let x = centred ? x0 + (oldW - width) / 2 : x0;
      if (x + width > lib.w * .98) x = Math.max(0, lib.w * .98 - width);
      el.setAttribute('x', x);
      // too wide for the symbol: shrink around the centre instead of spilling out
      const fit = Math.min(1, lib.w * .92 / Math.max(1, width)), cx = x + width / 2, y = el.getAttribute('y');
      if (fit < 1) el.setAttribute('transform', `translate(${cx} ${y}) scale(${fit}) translate(${-cx} ${-y})`);
      else el.removeAttribute('transform');
    }
  }

  function update() {
    if (failed) return fallback.update && fallback.update(inner);
    if (!lib) return;
    const key = choose();
    if (key !== shown) {
      shown = key;
      // gradient and clip ids are unique per library file; make them unique per instance too
      wrap.innerHTML = lib.variants[key].replace(/(\bid="|url\(#|href="#)([\w-]+)/g, `$1$2-${instance}`);
    }
    texts();
    if (lib.frames) {
      const moving = !!lib.variants[shown.split('@')[0] + '@1'];
      animated[moving ? 'add' : 'delete'](update);
    }
  }

  loadLib(sym.type).then(l => {
    if (!l) {
      failed = true;
      inner.replaceChildren(...fallback.nodes);
      return;
    }
    lib = l;
    wrap.setAttribute('transform', `scale(${sym.w / l.w} ${sym.h / l.h})`);
    update();
  });
  return {nodes: [inner], update, editable: sym.type === 'NumericSetpoint'};
}

// ---- assemble ------------------------------------------------------------------------------------------
const updaters = [];

function build(sym, screenSvg) {
  const widget = W[sym.type], draw = widget || R[sym.type] || R[classify(sym.type)] || R.generic;
  const hand = draw(sym), tags = T(sym);
  const useLib = LIB_INDEX[sym.type] && sym.type !== 'TrendChart';
  const part = useLib ? libSymbol(sym, hand) : hand;
  const outer = h('g', {class: 'enh enh-sym'});
  if (sym.tooltip) outer.append(h('title', {}, sym.tooltip));
  const inner = h('g', {transform: sym.transform}, part.nodes);
  outer.append(inner);

  if (sym.label) outer.append(h('text', {class: 'lbl', x: sym.x + sym.outerW / 2 + sym.labelDx, y: sym.y + sym.outerH + 12 + sym.labelDy}, sym.name));
  let readout = null;
  if (sym.readout && tags.value && !useLib) {
    readout = h('text', {class: 'val', x: sym.x + sym.outerW / 2, y: sym.y + sym.outerH + (sym.label ? 25 : 12)}, '---');
    outer.append(readout);
  }

  if (sym.control) {
    outer.classList.add('enh-ctl');
    if (sym.control.a === 'momentary') HOST.momentary(outer, sym.control.t);
    else outer.addEventListener('click', () => HOST.operate(sym.control.a, sym.control.t, sym.control.name));
  }
  if (part.editable) outer.classList.add('set');

  updaters.push(() => {
    const live = HOST.live(), sev = Math.max(0, ...['value', 'run', 'open'].filter(k => tags[k]).map(k => HOST.severity(tags[k])));
    const fault = tagOn(tags.fault) || sev === 2;
    const warn = !fault && (tagOn(tags.warn) || sev === 1);
    const active = tagOn(tags.run) || tagOn(tags.open) || tagOn(tags.closed) || (tags.speed ? HOST.val(tags.speed) > 0 : false);
    const lampLike = sym.type === 'LevelSwitch' || sym.type === 'ProximitySensor';
    outer.classList.toggle('fault', fault);
    outer.classList.toggle('warn', warn);
    outer.classList.toggle('active', active || (lampLike && tagOn(tags.value)));
    outer.classList.toggle('nodata', !live);
    if (part.update) part.update(inner);
    if (readout) readout.textContent = HOST.format(tags.value);
  });
  return outer;
}

for (const [i, screen] of HOST.model.screens.entries()) {
  const svg = document.querySelector(`svg.screen[data-screen="${i}"]`);
  if (!svg) continue;
  const layer = h('g', {class: 'enh'});
  for (const p of screen.pipes) {
    const el = document.getElementById(p.id);
    if (el && p.kind === 'pipe') { el.style.stroke = p.color; el.style.strokeWidth = p.width * .62; }
  }
  for (const sym of screen.symbols) layer.append(build(sym, svg));
  svg.append(layer);
}
HOST.onUpdate(() => updaters.forEach(fn => fn()));
