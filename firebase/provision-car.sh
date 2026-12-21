#!/bin/bash
# Provisiona o sentinela no carro: build, install e pré-seed do carId
# (config/turn + config/ice já devem existir no RTDB — ver turn-refresh.sh).
#
# Uso:
#   ./provision-car.sh [serial]        # serial adb, padrão <car-ip>:5555
#   CAR_ID=<32hex> ./provision-car.sh  # override; padrão lê car-id.txt
#
# IMPORTANTE: o sentinel.xml é gravado ANTES do app rodar pela primeira
# vez. Se o app já foi aberto, ele já gerou um carId próprio — o script
# detecta e pergunta se quer sobrescrever (apaga o prefs antigo).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SERIAL="${1:-<car-ip>:5555}"
PKG=dev.jelly.dashcam
PREFS="/data/data/$PKG/shared_prefs/sentinel.xml"

CAR_ID="${CAR_ID:-$(cat ~/.config/jelly/car-id.txt 2>/dev/null || true)}"
if [ -z "$CAR_ID" ]; then
    echo "Sem CAR_ID: defina CAR_ID=<32hex> ou rode turn-refresh.sh --bootstrap" >&2
    exit 1
fi
if ! echo "$CAR_ID" | grep -qE '^[0-9a-f]{32}$'; then
    echo "CAR_ID inválido (32 hex): $CAR_ID" >&2
    exit 1
fi

echo "== build"
bash "$ROOT/dashcam/build.sh"

echo "== adb install ($SERIAL)"
adb connect "$SERIAL" > /dev/null 2>&1 || true
adb -s "$SERIAL" install -r -g "$ROOT/dashcam/build/jellydashcam.apk"

EXISTING=$(adb -s "$SERIAL" shell "cat $PREFS 2>/dev/null" || true)
if echo "$EXISTING" | grep -q 'car_id'; then
    CUR=$(echo "$EXISTING" | sed -n 's/.*car_id">\([^<]*\)<.*/\1/p')
    if [ "$CUR" = "$CAR_ID" ]; then
        echo "== carId já provisionado ($CAR_ID) — nada a fazer"
    else
        echo "!! App já tem carId $CUR (diferente de $CAR_ID)"
        read -r -p "Sobrescrever? [s/N] " ans
        [ "$ans" = "s" ] || { echo "abortado"; exit 1; }
        adb -s "$SERIAL" shell "rm -f $PREFS"
        EXISTING=""
    fi
fi

if ! echo "$EXISTING" | grep -q 'car_id'; then
    echo "== gravando carId $CAR_ID"
    adb -s "$SERIAL" shell "mkdir -p /data/data/$PKG/shared_prefs"
    adb -s "$SERIAL" shell "printf '<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\" ?>\n<map><string name=\"car_id\">$CAR_ID</string></map>' > $PREFS"
    adb -s "$SERIAL" shell "chown system:system $PREFS && chmod 660 $PREFS"
fi

echo "== abrindo app"
adb -s "$SERIAL" shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 > /dev/null

echo ""
echo "OK — carro provisionado com carId $CAR_ID"
echo "Confira no app sentinela (status deve ficar online em ~30s)"
echo "Logs: adb -s $SERIAL logcat -s Sentinel Rtdb RtcSession FrameCapture NetMonitor"
