// Usage: node pack-symbols.mjs <symlib-dir> <out-dir>
// Copies the exported symbol files to <out-dir>/<Type>.<hash12>.json (content-addressed, so they can be cached forever)
// and prints the index {Type: {f: file, h: sha256}} as JSON for the bundle build.
import {createHash} from 'node:crypto';
import {copyFileSync, mkdirSync, readdirSync, readFileSync} from 'node:fs';
const [src, out] = process.argv.slice(2);
mkdirSync(out, {recursive: true});
const index = {};
for (const file of readdirSync(src).filter(f => /^[A-Z]\w*\.json$/.test(f))) {
  const bytes = readFileSync(`${src}/${file}`);
  const h = createHash('sha256').update(bytes).digest('hex');
  const name = `${file.slice(0, -5)}.${h.slice(0, 12)}.json`;
  copyFileSync(`${src}/${file}`, `${out}/${name}`);
  index[file.slice(0, -5)] = {f: name, h};
}
process.stdout.write(JSON.stringify(index));
