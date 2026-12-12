#!/usr/bin/env bash
# Jalankan relay Rust + tunnel cloudflared.
#
#   ./scripts/serve.sh              # relay + tunnel
#   ./scripts/serve.sh --no-tunnel  # relay sahaja
#
# Jika unit systemd volume-sync-* wujud, skrip ini menggunakan systemd.
# Jika tidak, ia guna nohup dan log ke /tmp/opencode/volume-sync/.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOG_DIR="${VOLUME_SYNC_LOG_DIR:-/tmp/opencode/volume-sync}"
EXPECT_TUNNEL=1
[[ "${1:-}" == "--no-tunnel" ]] && EXPECT_TUNNEL=0

if systemctl list-unit-files volume-sync-relay.service >/dev/null 2>&1; then
  sudo systemctl restart volume-sync-relay.service
  if [[ $EXPECT_TUNNEL -eq 1 ]]; then
    sudo systemctl restart volume-sync-tunnel.service
    sleep 4
  fi
  "$ROOT/scripts/tunnel-url.sh"
  exit 0
fi

PORT="${PORT:-8765}"
mkdir -p "$LOG_DIR"

BIN="$ROOT/relay/target/release/volume-sync-relay"
if [[ ! -x "$BIN" ]]; then
  echo "Membina relay Rust…"
  (cd "$ROOT/relay" && cargo build --release)
fi

if [[ -f "$LOG_DIR/relay.pid" ]]; then
  kill "$(cat "$LOG_DIR/relay.pid")" 2>/dev/null || true
  rm -f "$LOG_DIR/relay.pid"
fi
if [[ -f "$LOG_DIR/cloudflared.pid" ]]; then
  kill "$(cat "$LOG_DIR/cloudflared.pid")" 2>/dev/null || true
  rm -f "$LOG_DIR/cloudflared.pid"
fi
sleep 0.3

PORT="$PORT" nohup "$BIN" >"$LOG_DIR/relay.log" 2>&1 &
echo $! >"$LOG_DIR/relay.pid"
sleep 0.6

if ! curl -sf "http://127.0.0.1:$PORT/" >/dev/null; then
  echo "Relay gagal bermula. Lihat $LOG_DIR/relay.log" >&2
  exit 1
fi
echo "Relay: ws://127.0.0.1:$PORT/"
curl -s "http://127.0.0.1:$PORT/"; echo

[[ $EXPECT_TUNNEL -eq 0 ]] && exit 0

if ! command -v cloudflared >/dev/null; then
  echo "cloudflared tidak dijumpai." >&2
  exit 1
fi

: >"$LOG_DIR/cloudflared.log"
nohup cloudflared tunnel --url "http://127.0.0.1:$PORT" --no-autoupdate \
  --protocol http2 --logfile "$LOG_DIR/cloudflared.log" >/dev/null 2>&1 &
echo $! >"$LOG_DIR/cloudflared.pid"

for _ in $(seq 1 40); do
  URL="$(grep -oE 'https://[a-z0-9-]+\.trycloudflare\.com' "$LOG_DIR/cloudflared.log" | head -n1 || true)"
  [[ -n "$URL" ]] && break
  sleep 0.5
done

if [[ -z "${URL:-}" ]]; then
  echo "Tidak dapat URL tunnel. Lihat $LOG_DIR/cloudflared.log" >&2
  exit 1
fi

echo
echo "Tunnel awam : $URL"
echo "WebSocket   : ${URL/https:/wss:}/"
echo "Ujian       : node scripts/test-relay.mjs ${URL/https:/wss:}/"
