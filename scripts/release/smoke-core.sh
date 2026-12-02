#!/usr/bin/env bash
set -euo pipefail
smoke_root=$(mktemp -d)
smoke_pid=
trap 'if [[ -n "$smoke_pid" ]]; then kill "$smoke_pid" 2>/dev/null || true; wait "$smoke_pid" 2>/dev/null || true; fi; rm -rf "$smoke_root"' EXIT
chmod 755 "$smoke_root"
license_paths=(
    LICENSE
    MEMOS-LICENSE
    THIRD-PARTY-NOTICES.md
    third-party-licenses/Go/LICENSE
    third-party-licenses/Go/modules/modernc.org/sqlite/LICENSE
    third-party-licenses/Go/modules/github.com/modelcontextprotocol/go-sdk/LICENSE
)
if [[ "$1" == --archive ]]; then
    package_name=$(basename "$2" .tar.gz)
    tar -tzf "$2" >"$smoke_root/archive-list"
    for path in "${license_paths[@]}"; do
        grep -Fxq "$package_name/$path" "$smoke_root/archive-list" || { echo "Missing release license: $path" >&2; exit 1; }
    done
    exit
fi
if [[ "$1" == --image ]]; then
    license_dir="$smoke_root/licenses"
    mkdir "$license_dir"
    (
        container=$(docker create "$2")
        trap 'docker rm "$container" >/dev/null' EXIT
        docker cp "$container:/usr/share/licenses/moerise/." "$license_dir/"
    )
else
    license_dir=$(dirname "$1")
fi
for path in "${license_paths[@]}"; do
    test -s "$license_dir/$path" || { echo "Missing release license: $path" >&2; exit 1; }
done
for name in 'Go 标准库' 'web/MEMOS-LICENSE' 'modernc.org/sqlite' 'github.com/modelcontextprotocol/go-sdk' '@codemirror/view'; do
    grep -Fq "$name" "$license_dir/THIRD-PARTY-NOTICES.md"
done
smoke_port=$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()')
node --input-type=module - "$smoke_root" "$smoke_port" <<'JS'
import { readFileSync, writeFileSync } from 'node:fs';
import { randomBytes } from 'node:crypto';
const [root, port] = process.argv.slice(2);
const config = JSON.parse(readFileSync('config.example.json'));
config.state_dir = `${root}/state`;
config.index_dir = `${root}/index`;
config.cursor_secret = randomBytes(32).toString('hex');
config.access_tokens = [];
config.web = { enabled: true, public_origin: `http://127.0.0.1:${port}`, state_encryption_key: randomBytes(32).toString('base64') };
config.telemetry_forwarding = false;
config.notifications.enabled = false;
writeFileSync(`${root}/config.json`, JSON.stringify(config));
JS
if [[ "$1" == --image ]]; then
    docker run --rm --network host --user "$(id -u):$(id -g)" \
        --mount "type=bind,src=$smoke_root,dst=$smoke_root" "$2" \
        serve --config "$smoke_root/config.json" --port "$smoke_port" >"$smoke_root/server.log" 2>&1 &
else
    "$1" serve --config "$smoke_root/config.json" --host 127.0.0.1 --port "$smoke_port" >"$smoke_root/server.log" 2>&1 &
fi
smoke_pid=$!
if ! curl -fsS --retry 15 --retry-delay 1 --retry-connrefused --max-time 3 \
    "http://127.0.0.1:$smoke_port/health/live"; then
    cat "$smoke_root/server.log"
    exit 1
fi
curl -fsS --max-time 5 -o "$smoke_root/index.html" "http://127.0.0.1:$smoke_port/"
grep -q 'id="app"' "$smoke_root/index.html"
curl -fsS --compressed --max-time 5 -o /dev/null "http://127.0.0.1:$smoke_port/settings"
