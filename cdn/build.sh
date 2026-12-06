#!/usr/bin/env bash
# Builds and signs the enhanced HMI bundle and its symbol library into dist/v1/.
#   usage: ./build.sh <version> [private-key.pem]
# The symbol library is generated from the desktop's Java renderers (see SymbolLibraryExporter); run
# ./build-symbols.sh first whenever a renderer changed.
set -euo pipefail
version="${1:?version, e.g. 1.0.0}"
key="${2:-$HOME/.maramat/hmicdn-signing.pem}"
here="$(cd "$(dirname "$0")" && pwd)"
out="$here/dist/v1"
mkdir -p "$out"
[ -d "$here/build/symlib" ] || { echo "no symbol library: run ./build-symbols.sh first" >&2; exit 1; }
rm -rf "$out/symbols"
index="$(node "$here/tools/pack-symbols.mjs" "$here/build/symlib" "$out/symbols")"
node --check "$here/src/enhanced.js"
INDEX="$index" node -e '
const fs = require("fs"), src = fs.readFileSync(process.argv[1], "utf8");
if (!src.includes("/*LIB_INDEX*/{}")) throw new Error("placeholder missing");
fs.writeFileSync(process.argv[2], src.replace("/*LIB_INDEX*/{}", process.env.INDEX));
' "$here/src/enhanced.js" "$out/enhanced-$version.js"
sig="$(node "$here/tools/sign.mjs" "$key" "$version" "$out/enhanced-$version.js")"
printf '{"version":"%s","bundle":"enhanced-%s.js","sig":"%s","api":1}\n' "$version" "$version" "$sig" > "$out/manifest.json"
echo "built $out (version $version, $(ls "$out/symbols" | wc -l | tr -d ' ') library files)"
