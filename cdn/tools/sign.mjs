// Usage: node sign.mjs <private-key.pem> <version> <bundle.js>   -> prints the signature (hex)
import {createHash, createPrivateKey, sign} from 'node:crypto';
import {readFileSync} from 'node:fs';
const [key, version, file] = process.argv.slice(2);
if (!key || !version || !file) { console.error('usage: sign.mjs <private-key.pem> <version> <bundle.js>'); process.exit(2); }
const digest = createHash('sha256').update(readFileSync(file)).digest('hex');
const message = Buffer.from(`MARAHMI1\n${version}\n${digest}`);
process.stdout.write(sign(null, message, createPrivateKey(readFileSync(key))).toString('hex'));
