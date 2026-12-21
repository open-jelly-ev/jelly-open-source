#!/bin/bash
# Gerencia a credencial TURN do Cloudflare Realtime no RTDB do sentinela.
#
#   --bootstrap   escreve cars/{carId}/config/turn = {keyId, token} UMA vez.
#                 Depois disso o próprio carro renova config/ice sozinho
#                 (maybeRefreshTurn no heartbeat — sem cron, sem rodada diária).
#
#   (sem flag)    gera uma credencial (TTL 24h) e publica em config/ice
#                 manualmente — fallback/debug.
#
# Uso:
#   TURN_KEY_ID=xxx TURN_KEY_API_TOKEN=yyy CAR_ID=<32hex> \
#       ./turn-refresh.sh [--bootstrap]
#
# O TURN_KEY_ID + TURN_KEY_API_TOKEN saem do dashboard Cloudflare:
#   Calls → TURN keys → Create (o secret só é mostrado uma vez).
# O CAR_ID aparece na UI do app Jelly Dashcam no carro.
set -euo pipefail

# config local (gitignored) — ver ../firebase.env.example
[ -f "$(dirname "$0")/firebase.env" ] && . "$(dirname "$0")/firebase.env"

command -v jq > /dev/null || { echo "precisa de jq (brew install jq)" >&2; exit 1; }

: "${TURN_KEY_ID:?defina TURN_KEY_ID}"
: "${TURN_KEY_API_TOKEN:?defina TURN_KEY_API_TOKEN}"
: "${CAR_ID:?defina CAR_ID (32 hex da UI do app)}"

RTDB="${RTDB_URL:?defina RTDB_URL (ex: https://your-project-default-rtdb.firebaseio.com)}"

if [ "${1:-}" = "--bootstrap" ]; then
    jq -n --arg k "$TURN_KEY_ID" --arg t "$TURN_KEY_API_TOKEN" \
        '{keyId: $k, token: $t}' |
    curl -fsS -X PUT -H "Content-Type: application/json" -d @- \
        "$RTDB/cars/$CAR_ID/config/turn.json" > /dev/null
    echo "config/turn gravado em cars/$CAR_ID — o carro renova config/ice sozinho."
    exit 0
fi

RESP=$(curl -fsS -X POST \
    -H "Authorization: Bearer $TURN_KEY_API_TOKEN" \
    -H "Content-Type: application/json" \
    -d '{"ttl": 86400}' \
    "https://rtc.live.cloudflare.com/v1/turn/keys/$TURN_KEY_ID/credentials/generate-ice-servers")

# Resposta é {"iceServers": [{urls,username?,credential?}]} — já é o
# array que config/ice espera (formato RTCPeerConnection).
ICE=$(echo "$RESP" | jq '.iceServers')

curl -fsS -X PUT -H "Content-Type: application/json" -d "$ICE" \
    "$RTDB/cars/$CAR_ID/config/ice.json" > /dev/null
curl -fsS -X PUT -H "Content-Type: application/json" \
    -d "$(( $(date +%s) * 1000 + 86400000 ))" \
    "$RTDB/cars/$CAR_ID/config/iceExp.json" > /dev/null

echo "config/ice atualizado em cars/$CAR_ID — credencial válida por 24h"
echo "$ICE" | jq -r '.[0].urls[]' | sed 's/^/  /'
