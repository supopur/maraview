#!/usr/bin/env bash
# Uploads dist/updates to the CDN server. usage: ./deploy.sh   (run node release.mjs add/sign first)
# Files are uploaded first and never overwritten; the manifest goes last, renamed into place in one step,
# so a client never sees a manifest that names a file that is not there yet.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
src="$here/../dist/updates"
host="${CDN_HOST:-edesk@10.1.1.10}"
dir="${CDN_DIR:-docker/hmicdn}"
[ -f "$src/manifest.json" ] || { echo "no $src/manifest.json: run node release.mjs add ... first" >&2; exit 1; }
node "$here/release.mjs" status
ssh "$host" "mkdir -p $dir/www/updates"
rsync -rt --ignore-existing --exclude manifest.json "$src/" "$host:$dir/www/updates/"
scp -q "$src/manifest.json" "$host:$dir/www/updates/.manifest.json.tmp"
ssh "$host" "chmod -R a+rX $dir/www/updates && mv $dir/www/updates/.manifest.json.tmp $dir/www/updates/manifest.json"
echo "published: https://hmicdn.maramat.cz/updates/manifest.json"
