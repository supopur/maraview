#!/usr/bin/env node
// Builds the signed update channel served at https://hmicdn.maramat.cz/updates/ (see README.md).
//
//   node release.mjs keygen [key.pem]                       new Ed25519 release key; prints the public key
//   node release.mjs add <product> <target> <file> [--version x.y.z] [--notes text] [--key key.pem]
//        product: maraflow | maraview | firmware      target: windows-x64, macos-aarch64, linux-x64 (apps)
//        firmware: version and model come from the MARAFW tag inside the .bin, target is "bin"
//   node release.mjs sign [--key key.pem]                   re-sign (refreshes issued/expires)
//   node release.mjs status                                 verify dist/updates/manifest.json and list it
//
// The manifest is one file: {"payload": "<manifest JSON as a string>", "sig": "<hex>"}. The signature is
// Ed25519 over "MARAUPD1\n" + payload, so the payload and its signature are always replaced together.
// Files go to dist/updates/<product>/<version>/<name> and are never overwritten once published.
import {createHash, createPrivateKey, createPublicKey, generateKeyPairSync, sign, verify} from 'node:crypto';
import {copyFileSync, existsSync, mkdirSync, readFileSync, renameSync, writeFileSync, chmodSync} from 'node:fs';
import {basename, dirname, join, resolve} from 'node:path';
import {homedir} from 'node:os';
import {fileURLToPath} from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const OUT = resolve(process.env.UPDATES_DIST || join(HERE, '..', 'dist', 'updates'));
const MANIFEST = join(OUT, 'manifest.json');
const DEFAULT_KEY = join(homedir(), '.maramat', 'update-signing.pem');
const PUBLIC_URL = process.env.UPDATES_URL || 'https://hmicdn.maramat.cz/updates/manifest.json';
const PREFIX = 'MARAUPD1\n';
const VALID_DAYS = 365;
const APP_TARGETS = new Set(['windows-x64', 'macos-aarch64', 'macos-x64', 'linux-x64']);
const MODEL_NAMES = {'0407': 'Duino - S'};
const SPKI_PREFIX = Buffer.from('302a300506032b6570032100', 'hex');

const die = (msg) => { console.error(`release: ${msg}`); process.exit(1); };
const opt = (args, name, def) => { const i = args.indexOf(name); if (i < 0) return def; const v = args[i + 1]; args.splice(i, 2); return v; };
const isVersion = (v) => /^\d{1,3}\.\d{1,3}\.\d{1,3}$/.test(v);
const cmpVersion = (a, b) => { const x = a.split('.').map(Number), y = b.split('.').map(Number); for (let i = 0; i < 3; i++) if (x[i] !== y[i]) return x[i] - y[i]; return 0; };
const sha256 = (buf) => createHash('sha256').update(buf).digest('hex');
const rawPublicKey = (key) => createPublicKey(key).export({format: 'der', type: 'spki'}).subarray(SPKI_PREFIX.length);

function readKey(path) {
    if (!existsSync(path)) die(`no signing key at ${path} (create one with: node release.mjs keygen)`);
    return createPrivateKey(readFileSync(path));
}

function openEnvelope(text) {
    const env = JSON.parse(text);
    if (typeof env.payload !== 'string' || typeof env.sig !== 'string') throw new Error('not a signed manifest');
    return {env, manifest: JSON.parse(env.payload)};
}

function checkSignature(env, publicKeyHex) {
    const key = createPublicKey({key: Buffer.concat([SPKI_PREFIX, Buffer.from(publicKeyHex, 'hex')]), format: 'der', type: 'spki'});
    return verify(null, Buffer.from(PREFIX + env.payload), key, Buffer.from(env.sig, 'hex'));
}

// The local copy is the working state. If there is none yet, start from what the server publishes,
// so products released from another machine are not dropped.
async function loadManifest(key) {
    if (existsSync(MANIFEST)) {
        try {
            const {env, manifest} = openEnvelope(readFileSync(MANIFEST, 'utf8'));
            if (!checkSignature(env, rawPublicKey(key).toString('hex'))) die(`${MANIFEST} is not signed by this key`);
            return manifest;
        } catch (e) {
            die(`corrupt local ${MANIFEST}: ${e.message}`);
        }
    }
    try {
        const res = await fetch(PUBLIC_URL, {cache: 'no-store'});
        if (res.ok) {
            const {env, manifest} = openEnvelope(await res.text());
            if (!checkSignature(env, rawPublicKey(key).toString('hex'))) die(`the published manifest is not signed by this key`);
            console.log(`started from the published manifest (seq ${manifest.seq})`);
            return manifest;
        }
        if (res.status !== 404) die(`could not read ${PUBLIC_URL}: HTTP ${res.status}`);
    } catch (e) {
        die(`could not read ${PUBLIC_URL} (${e.message}); set UPDATES_URL or create ${MANIFEST} first`);
    }
    return {format: 1, seq: 0, products: {}};
}

function writeSigned(manifest, key) {
    const now = new Date();
    // seq only ever grows, so a client never accepts an older manifest after a newer one
    manifest.seq = Math.max(Math.floor(now.getTime() / 1000), (manifest.seq || 0) + 1);
    manifest.issued = now.toISOString().replace(/\.\d+Z$/, 'Z');
    manifest.expires = new Date(now.getTime() + VALID_DAYS * 86400e3).toISOString().replace(/\.\d+Z$/, 'Z');
    const payload = JSON.stringify(manifest, null, 2);
    const sig = sign(null, Buffer.from(PREFIX + payload), key).toString('hex');
    mkdirSync(OUT, {recursive: true});
    const tmp = `${MANIFEST}.tmp.${process.pid}`;
    writeFileSync(tmp, JSON.stringify({payload, sig}) + '\n');
    renameSync(tmp, MANIFEST);
    console.log(`signed ${MANIFEST} (seq ${manifest.seq}, expires ${manifest.expires})`);
}

function firmwareTag(buf) {
    const m = /MARAFW:(\d{1,3}\.\d{1,3}\.\d{1,3}):([0-9a-f]{4});/.exec(buf.toString('latin1'));
    if (!m) die('no MARAFW:<version>:<model>; tag in the image: is it a release build of F407PLC?');
    return {version: m[1], model: m[2]};
}

async function cmdAdd(args) {
    const keyPath = opt(args, '--key', DEFAULT_KEY);
    let version = opt(args, '--version', undefined);
    const notes = opt(args, '--notes', '');
    const [product, target, file] = args;
    if (!product || !target || !file) die('usage: add <product> <target> <file> [--version x.y.z] [--notes text]');
    if (!existsSync(file)) die(`no such file: ${file}`);
    const data = readFileSync(file);
    let id, entry;
    if (product === 'firmware') {
        if (target !== 'bin') die('firmware target must be "bin"');
        if (!file.endsWith('.bin')) die('firmware must be the .bin image');
        const tag = firmwareTag(data);
        if (version && version !== tag.version) die(`the image says ${tag.version}, not ${version}`);
        version = tag.version;
        id = `firmware-${tag.model}`;
        entry = {name: MODEL_NAMES[tag.model] || `model ${tag.model}`, model: parseInt(tag.model, 16)};
    } else if (product === 'maraflow' || product === 'maraview') {
        if (!APP_TARGETS.has(target)) die(`target must be one of ${[...APP_TARGETS].join(', ')}`);
        if (!version) {
            const m = /(\d+\.\d+\.\d+)/.exec(basename(file));
            if (!m) die('pass --version (none in the file name)');
            version = m[1];
        }
        id = product;
        entry = {name: product === 'maraflow' ? 'MaraFlow' : 'Maraview'};
    } else {
        die(`unknown product ${product}`);
    }
    if (!isVersion(version)) die(`bad version ${version}`);
    const name = basename(file);
    if (!/^[A-Za-z0-9._-]+$/.test(name)) die(`file name ${name} must be plain (letters, digits, . _ -)`);

    const key = readKey(keyPath);
    const manifest = await loadManifest(key);
    const prev = manifest.products[id];
    if (prev && cmpVersion(version, prev.version) < 0) die(`${id} is already at ${prev.version}; refusing to go back to ${version}`);

    const rel = `${product === 'firmware' ? id : product}/${version}/${name}`;
    const dest = join(OUT, rel);
    const digest = sha256(data);
    if (existsSync(dest) && sha256(readFileSync(dest)) !== digest) die(`${rel} already exists with other content: published files are immutable, bump the version`);
    mkdirSync(dirname(dest), {recursive: true});
    copyFileSync(file, dest);

    const same = prev && prev.version === version;
    manifest.products[id] = {
        ...entry,
        version,
        notes: notes || (same ? prev.notes : ''),
        files: {...(same ? prev.files : {}), [target]: {url: rel, sha256: digest, size: data.length}},
    };
    writeSigned(manifest, key);
    console.log(`${id} ${version} ${target}: ${rel} (${data.length} B)`);
}

function cmdKeygen(args) {
    const path = args[0] || DEFAULT_KEY;
    if (existsSync(path)) die(`${path} already exists; refusing to overwrite a signing key`);
    const {privateKey} = generateKeyPairSync('ed25519');
    mkdirSync(dirname(path), {recursive: true});
    writeFileSync(path, privateKey.export({format: 'pem', type: 'pkcs8'}), {mode: 0o600});
    chmodSync(path, 0o600);
    console.log(`wrote ${path} (back it up offline; never copy it to the server)`);
    console.log(`public key: ${rawPublicKey(privateKey).toString('hex')}`);
    console.log('put that line into src/main/resources/update-signing.pub of MaraFlow and Maraview');
}

function cmdStatus() {
    if (!existsSync(MANIFEST)) die(`no ${MANIFEST}`);
    let env, manifest;
    try {
        ({env, manifest} = openEnvelope(readFileSync(MANIFEST, 'utf8')));
    } catch (e) {
        die(`corrupt ${MANIFEST}: ${e.message}`);
    }
    const pubFile = join(HERE, '..', '..', 'src', 'main', 'resources', 'update-signing.pub');
    if (existsSync(pubFile)) {
        const ok = checkSignature(env, readFileSync(pubFile, 'utf8').trim());
        console.log(`signature vs ${pubFile}: ${ok ? 'OK' : 'BAD'}`);
        if (!ok) process.exitCode = 1;
    }
    console.log(`seq ${manifest.seq}, issued ${manifest.issued}, expires ${manifest.expires}`);
    const msLeft = Date.parse(manifest.expires) - Date.now();
    if (!Number.isFinite(msLeft) || msLeft <= 0) {
        console.error('ERROR: manifest has expired!');
        process.exitCode = 1;
    } else if (msLeft < 30 * 86400e3) {
        console.warn(`WARNING: manifest expires in ${Math.ceil(msLeft / 86400e3)} day(s)`);
    }
    for (const [id, p] of Object.entries(manifest.products)) {
        for (const [t, f] of Object.entries(p.files)) {
            const local = join(OUT, f.url);
            const state = !existsSync(local) ? 'missing locally' : sha256(readFileSync(local)) === f.sha256 ? 'ok' : 'HASH MISMATCH';
            console.log(`  ${id} ${p.version} ${t}: ${f.url} ${f.size} B ${state}`);
            if (state !== 'ok') process.exitCode = 1;
        }
    }
}

const [cmd, ...args] = process.argv.slice(2);
if (cmd === 'keygen') cmdKeygen(args);
else if (cmd === 'add') await cmdAdd(args);
else if (cmd === 'sign') { const k = readKey(opt(args, '--key', DEFAULT_KEY)); writeSigned(await loadManifest(k), k); }
else if (cmd === 'status') cmdStatus();
else die('usage: release.mjs keygen | add | sign | status (see the top of this file)');
