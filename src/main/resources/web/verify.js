'use strict';
// Signature check for the enhanced-HMI bundle. Plain-HTTP pages have no crypto.subtle, so SHA-256,
// SHA-512 and Ed25519 (RFC 8032) are implemented here. The round constants are derived from the
// primes instead of being typed in, and the whole file is tested against Node's crypto.
const HMI_VERIFY = (() => {
const primes = [];
for (let n = 2; primes.length < 80; n++) if (primes.every(p => n % p)) primes.push(n);
const root = (v, k) => {            // floor of the k-th root of a BigInt
  let x = 1n << BigInt(Math.ceil(v.toString(2).length / k) + 1);
  for (;;) {
    const y = ((BigInt(k) - 1n) * x + v / x ** (BigInt(k) - 1n)) / BigInt(k);
    if (y >= x) return x;
    x = y;
  }
};
const frac = (p, k, bits) => root(BigInt(p) << BigInt(bits * k), k) & ((1n << BigInt(bits)) - 1n);
const K256 = primes.slice(0, 64).map(p => Number(frac(p, 3, 32)));
const H256 = primes.slice(0, 8).map(p => Number(frac(p, 2, 32)));
const K512 = primes.map(p => frac(p, 3, 64));
const H512 = primes.slice(0, 8).map(p => frac(p, 2, 64));

function pad(bytes, block, lenBytes) {
  const n = bytes.length, total = Math.ceil((n + 1 + lenBytes) / block) * block, out = new Uint8Array(total);
  out.set(bytes);
  out[n] = 0x80;
  new DataView(out.buffer).setBigUint64(total - 8, BigInt(n) * 8n);
  return out;
}

function sha256(bytes) {
  const data = pad(bytes, 64, 8), v = new DataView(data.buffer), h = H256.slice(), w = new Int32Array(64);
  const rot = (x, n) => (x >>> n) | (x << (32 - n));
  for (let off = 0; off < data.length; off += 64) {
    for (let i = 0; i < 16; i++) w[i] = v.getInt32(off + 4 * i);
    for (let i = 16; i < 64; i++) {
      const a = w[i - 15], b = w[i - 2];
      w[i] = (w[i - 16] + (rot(a, 7) ^ rot(a, 18) ^ (a >>> 3)) + w[i - 7] + (rot(b, 17) ^ rot(b, 19) ^ (b >>> 10))) | 0;
    }
    let [a, b, c, d, e, f, g, hh] = h;
    for (let i = 0; i < 64; i++) {
      const t1 = (hh + (rot(e, 6) ^ rot(e, 11) ^ rot(e, 25)) + ((e & f) ^ (~e & g)) + K256[i] + w[i]) | 0;
      const t2 = ((rot(a, 2) ^ rot(a, 13) ^ rot(a, 22)) + ((a & b) ^ (a & c) ^ (b & c))) | 0;
      hh = g; g = f; f = e; e = (d + t1) | 0; d = c; c = b; b = a; a = (t1 + t2) | 0;
    }
    [a, b, c, d, e, f, g, hh].forEach((x, i) => h[i] = (h[i] + x) | 0);
  }
  const out = new Uint8Array(32), ov = new DataView(out.buffer);
  h.forEach((x, i) => ov.setInt32(4 * i, x));
  return out;
}

const M64 = (1n << 64n) - 1n;
function sha512(bytes) {
  const data = pad(bytes, 128, 16), v = new DataView(data.buffer), h = H512.slice(), w = new Array(80);
  const rot = (x, n) => ((x >> BigInt(n)) | (x << BigInt(64 - n))) & M64;
  for (let off = 0; off < data.length; off += 128) {
    for (let i = 0; i < 16; i++) w[i] = v.getBigUint64(off + 8 * i);
    for (let i = 16; i < 80; i++) {
      const a = w[i - 15], b = w[i - 2];
      w[i] = (w[i - 16] + (rot(a, 1) ^ rot(a, 8) ^ (a >> 7n)) + w[i - 7] + (rot(b, 19) ^ rot(b, 61) ^ (b >> 6n))) & M64;
    }
    let [a, b, c, d, e, f, g, hh] = h;
    for (let i = 0; i < 80; i++) {
      const t1 = (hh + (rot(e, 14) ^ rot(e, 18) ^ rot(e, 41)) + ((e & f) ^ (~e & M64 & g)) + K512[i] + w[i]) & M64;
      const t2 = ((rot(a, 28) ^ rot(a, 34) ^ rot(a, 39)) + ((a & b) ^ (a & c) ^ (b & c))) & M64;
      hh = g; g = f; f = e; e = (d + t1) & M64; d = c; c = b; b = a; a = (t1 + t2) & M64;
    }
    [a, b, c, d, e, f, g, hh].forEach((x, i) => h[i] = (h[i] + x) & M64);
  }
  const out = new Uint8Array(64), ov = new DataView(out.buffer);
  h.forEach((x, i) => ov.setBigUint64(8 * i, x));
  return out;
}

// ---- Ed25519 -----------------------------------------------------------------------------------
const P = (1n << 255n) - 19n;
const L = (1n << 252n) + 27742317777372353535851937790883648493n;
const mod = (a, m = P) => ((a % m) + m) % m;
const pow = (b, e, m = P) => { let r = 1n; b = mod(b, m); for (; e > 0n; e >>= 1n, b = b * b % m) if (e & 1n) r = r * b % m; return r; };
const inv = a => pow(a, P - 2n);
const D = mod(-121665n * inv(121666n));
const SQRT_M1 = pow(2n, (P - 1n) / 4n);
const fromLE = bytes => bytes.reduceRight((n, b) => (n << 8n) | BigInt(b), 0n);
const toLE = (n, len) => Uint8Array.from({length: len}, (_, i) => Number((n >> BigInt(8 * i)) & 255n));

function decode(bytes) {
  const raw = fromLE(bytes), sign = raw >> 255n, y = raw & ((1n << 255n) - 1n);
  if (y >= P) return null;
  const y2 = y * y % P, u = mod(y2 - 1n), v = mod(D * y2 + 1n);
  let x = u * pow(v, 3n) % P * pow(u * pow(v, 7n), (P - 5n) / 8n) % P;
  if (mod(v * x * x - u) !== 0n) x = x * SQRT_M1 % P;
  if (mod(v * x * x - u) !== 0n) return null;
  if (x === 0n && sign === 1n) return null;
  if ((x & 1n) !== sign) x = mod(-x);
  return [x, y, 1n, x * y % P];
}
function encode([x, y, z]) {
  const zi = inv(z), ax = x * zi % P, ay = y * zi % P;
  return toLE(ay | ((ax & 1n) << 255n), 32);
}
function add([x1, y1, z1, t1], [x2, y2, z2, t2]) {
  const a = (y1 - x1) * (y2 - x2) % P, b = (y1 + x1) * (y2 + x2) % P, c = t1 * 2n * D * t2 % P, d = z1 * 2n * z2 % P;
  const e = b - a, f = d - c, g = d + c, h = b + a;
  return [mod(e * f), mod(g * h), mod(f * g), mod(e * h)];
}
function mul(point, k) {
  let r = [0n, 1n, 1n, 0n];
  for (; k > 0n; k >>= 1n, point = add(point, point)) if (k & 1n) r = add(r, point);
  return r;
}
const BASE = decode(toLE(4n * inv(5n) % P, 32));

function verify(sig, message, pub) {
  if (sig.length !== 64 || pub.length !== 32) return false;
  const a = decode(pub), r = decode(sig.subarray(0, 32)), s = fromLE(sig.subarray(32));
  if (!a || !r || s >= L) return false;
  const buf = new Uint8Array(64 + message.length);
  buf.set(sig.subarray(0, 32));
  buf.set(pub, 32);
  buf.set(message, 64);
  const h = fromLE(sha512(buf)) % L;
  const left = encode(mul(BASE, s)), right = encode(add(r, mul(a, h)));
  return left.every((b, i) => b === right[i]);
}

const hex = bytes => [...bytes].map(b => b.toString(16).padStart(2, '0')).join('');
const unhex = s => Uint8Array.from(s.match(/../g) || [], h => parseInt(h, 16));
const utf8 = s => new TextEncoder().encode(s);

// The signed message names the product and version, so a signature cannot be replayed for another file.
function verifyBundle(bundleBytes, version, sigHex, pubHex) {
  const message = utf8('MARAHMI1\n' + version + '\n' + hex(sha256(bundleBytes)));
  return verify(unhex(sigHex), message, unhex(pubHex));
}
return {verifyBundle, sha256, sha512, verify, hex, unhex};
})();
if (typeof module !== 'undefined') module.exports = HMI_VERIFY;
