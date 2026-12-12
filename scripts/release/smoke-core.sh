#!/usr/bin/env bash
set -euo pipefail
smoke_root=$(mktemp -d)
smoke_port=$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()')
smoke_pid=
stop_core() {
    if [[ -n "$smoke_pid" ]]; then
        kill "$smoke_pid" 2>/dev/null || true
        wait "$smoke_pid" 2>/dev/null || true
        smoke_pid=
    fi
}
trap 'stop_core; rm -rf "$smoke_root"' EXIT
chmod 755 "$smoke_root"
unset MOERISE_CURSOR_SECRET MOERISE_STATE_ENCRYPTION_KEY MOERISE_SETUP_TOKEN
node --input-type=module - "$smoke_root" "$smoke_port" <<'JS'
import { readFileSync, writeFileSync } from 'node:fs';
const [root, port] = process.argv.slice(2);
const config = JSON.parse(readFileSync('config.example.json'));
config.state_dir = `${root}/state`;
config.index_dir = `${root}/index`;
delete config.cursor_secret;
config.access_tokens = [];
config.web = { enabled: true, public_origin: `http://127.0.0.1:${port}` };
config.telemetry_forwarding = false;
config.notifications.enabled = false;
writeFileSync(`${root}/config.json`, JSON.stringify(config));
JS
start_core() {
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
}
check_settings() {
    node --input-type=module - "$smoke_root" "$smoke_port" "$1" <<'JS'
import assert from 'node:assert/strict';
import { readFileSync, statSync } from 'node:fs';
const [root, port, phase] = process.argv.slice(2);
const origin = `http://127.0.0.1:${port}`;
const credentials = { username: 'core-smoke', password: 'local smoke test account' };
const keys = `${root}/state/instance-keys.json`;
assert.equal(statSync(keys).mode & 0o777, 0o600);
let cookie, csrf;
async function api(method, resource, body, status = 200) {
    const headers = { Origin: origin, 'Content-Type': 'application/json' };
    if (cookie) Object.assign(headers, { Cookie: cookie, 'X-CSRF-Token': csrf });
    const response = await fetch(`${origin}/api/app/v1/${resource}`, {
        method, headers, body: JSON.stringify(body), signal: AbortSignal.timeout(5_000),
    });
    assert.equal(response.status, status, `${method} ${resource}`);
    const sessionCookie = response.headers.get('set-cookie');
    if (sessionCookie) cookie = sessionCookie.split(';')[0];
    return status === 204 ? null : response.json();
}
if (phase === 'save') {
    const setup_token = readFileSync(`${root}/state/.setup-token`, 'utf8').trim();
    await api('POST', 'setup', { ...credentials, setup_token }, 204);
}
csrf = (await api('POST', 'session', credentials)).csrf_token;
const product = await api('GET', 'settings');
if (phase === 'save') {
    await api('PATCH', 'settings', { version: product.version, settings: { timezone: 'Asia/Tokyo' } });
} else {
    assert.equal(product.settings.timezone, 'Asia/Tokyo');
}
JS
}
start_core "$@"
curl -fsS --max-time 5 -o "$smoke_root/index.html" "http://127.0.0.1:$smoke_port/"
grep -q 'id="app"' "$smoke_root/index.html"
curl -fsS --compressed --max-time 5 -o /dev/null "http://127.0.0.1:$smoke_port/settings"
check_settings save
stop_core
start_core "$@"
check_settings read
