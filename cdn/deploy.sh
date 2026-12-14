#!/usr/bin/env bash
# Copies dist/v1 to the CDN server. usage: ./deploy.sh   (run ./build.sh <version> first)
# Old bundle versions stay on the server, so PLC pages pinned to an older manifest keep working.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
host="${CDN_HOST:-edesk@10.1.1.10}"
dir="${CDN_DIR:-docker/hmicdn}"
ssh "$host" "mkdir -p $dir/www/v1/symbols"
scp "$here/server/docker-compose.yml" "$here/server/nginx.conf" "$host:$dir/"
# library files are content-addressed (name carries the hash), so they are only ever added
scp -q "$here"/dist/v1/symbols/*.json "$host:$dir/www/v1/symbols/"
# bundles first, manifest last: the manifest must never point at a file that is not there yet
scp $(ls "$here"/dist/v1/enhanced-*.js) "$host:$dir/www/v1/"
scp "$here/dist/v1/manifest.json" "$host:$dir/www/v1/"
ssh "$host" "cd $dir && docker compose up -d && (docker compose exec -T nginx nginx -s reload || docker compose restart) && docker compose ps"
