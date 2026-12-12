#!/usr/bin/env bash
# Cetak URL relay awam semasa (tunnel bernama: URL tetap).
set -euo pipefail

echo "Tunnel bernama : https://volume-sync.wanzul-hosting.com/"
echo "WebSocket      : wss://volume-sync.wanzul-hosting.com/"
echo "Health         : $(curl -s --max-time 10 https://volume-sync.wanzul-hosting.com/ || echo 'tiada respons')"

if [[ -f /var/log/volume-sync-tunnel.log ]]; then
  QUICK="$(grep -oE 'https://[a-z0-9-]+\.trycloudflare\.com' /var/log/volume-sync-tunnel.log | tail -1 || true)"
  [[ -n "$QUICK" ]] && echo "Quick tunnel   : $QUICK (jika digunakan)"
fi
