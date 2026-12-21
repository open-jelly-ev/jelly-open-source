# jelly — apps e docs para a central do Geely EX2 (IHU629G)

Apps próprios e documentação da central multimídia **IHU629G**
(ECARX / Flyme Auto sobre **Android 9** API 28, build `PQ2A.190405.003`
**test-keys**) — testado no Geely EX2.

Objetivo: documentar como a plataforma funciona e viabilizar apps
próprios — dashcam usando as câmeras do carro, loja de apps,
sentinela remota, cliente não-oficial da cloud Geely.

## Layout

| pasta | conteúdo |
|---|---|
| `dashcam/` | Jelly Dashcam (`dev.jelly.dashcam`): gravação contínua das 4 câmeras + telemetria + sentinela (RTDB/WebRTC) |
| `netprobe/` | Jelly NetProbe (`dev.jelly.netprobe`): sonda de conectividade em JSONL |
| `settings/` | Jelly Settings (`dev.jelly.settings`): ajustes escondidos da IHU (volume do bip do sensor de ré via adaptapi ECARX) |
| `store/` | Jelly Store (`dev.jelly.store`): loja de apps na central |
| `sentinel/` | Jelly Sentinel (`dev.jelly.sentinel`): app Flutter do celular (companion do dashcam) |
| `jelly-app/` | Jelly (`dev.jelly.app`): cliente não-oficial do My Geely — app + functions + push-listener |
| `docs/` | documentação da plataforma: VHAL, câmeras 360, com.ex.auto, cloud Geely, backend |
| `keys/` | testkey `platform` do AOSP — usada para assinar os apps (platform-signed) |
| `refs/` | submodules de projetos open-source de referência (EVCam, geely-connect, geely-global-ha) |
| `firebase/` | rules do RTDB e scripts (TURN/Cloudflare, provisionamento) |
| `publish.sh` | publica apps num bucket público GCS (`index.json` + APKs) |

## O que a plataforma permite (resumo)

- **A IHU roda build `test-keys`** — a chave `platform` pública do AOSP
  (em `keys/`) é aceita como platform signature. Um APK assinado com ela
  herda `android.uid.system` + permissões signature (`CAR_*`, `REBOOT`…),
  e o recovery aceita `update.zip` assinado com a mesma chave.
- **`ro.secure=0` num build `user`** — o `adbd` roda como **root**
  (`adb shell id` → uid=0). Com ADB você tem shell root direto.
- **Acesso privilegiado**: alguns recursos (ADB TCP na rede, uid
  `android.uid.system`) exigem provisionamento com acesso privilegiado
  à unidade. Este repo não documenta o procedimento.
- **Câmeras não passam pela Camera2** (0 devices). O feed 360° vem do
  serviço binder `bdstar.render.engine` (EVS vendor) via transações
  Parcel; `previewType="dvr"` entrega um mosaico 1920×800 com as 4
  câmeras numa SurfaceTexture. → `docs/cameras-360.md`
- **VHAL**: ~1700 propriedades nomeadas — `dumpsys car_service` gera
  o mapa na sua unidade (ver `docs/vhal.md`)
  (`dumpsys car_service`) — marcha, velocidade, HVAC, portas, DVR, AVM,
  radar, bateria… acessíveis via `CarPropertyManager` por reflexão.
- **com.ex.auto** é o hub privilegiado da comunidade: telemetria TCP
  :47800 (NDJSON), floater widgets, playbooks remotos, licenças por XDSN.
  → `docs/com-ex-auto.md`
- **Guia para escrever o próprio app**: `docs/como-fazer-seu-app.md`
- **Cloud Geely** (My Geely / TSP): mapa de API, internals do app oficial
  e como inspecionar — `docs/geely-cloud/`

## Setup rápido

Backend do zero (Firebase, bucket da loja, IAM):
**`docs/backend-setup.md`**

```bash
# apps de carro (sem Gradle — build manual)
cd dashcam && ./build.sh        # → build/jellydashcam.apk
cd ../store && ./build.sh       # → build/jellystore.apk

# config por instalação — copiar os *.example e ajustar
cp dashcam/local.properties.example dashcam/local.properties   # RTDB do seu Firebase
cp store/local.properties.example   store/local.properties     # URL do index.json da sua loja
cp .firebaserc.example .firebaserc
cp firebase.json.example firebase.json
cp store.env.example store.env

# apps Flutter
cd sentinel && cp lib/firebase_options.example.dart lib/firebase_options.dart
flutter analyze && flutter test
```

Requisitos: Android SDK (`$ANDROID_HOME` ou `~/Library/Android/sdk` com
build-tools + platform), JDK (homebrew openjdk ou JBR do Android
Studio), `gsutil`/`gcloud` (só para `publish.sh`), Flutter.

## Loja de apps (Jelly Store)

`publish.sh` publica APKs num bucket GCS público seu — `index.json` +
binários, **zero autenticação no carro** e nenhuma credencial no APK.

- `./publish.sh dashcam|netprobe|settings|store|all` — builda, extrai
  badging, sobe o APK e faz merge do `index.json` (sha256 + size).
- `./publish.sh <arquivo.apk|.apkm>` — publica binário de terceiro
  (`.apkm` = bundle base+splits, instalado numa sessão só).
- `./publish.sh reindex` — reconstrói `versions[]` varrendo o bucket.
- `index.json` mantém `versions[]` por app — qualquer versão pode ser
  (re)instalada; versão menor vira "Downgrade" via `pm install -d`.
- Instalação silenciosa via `PackageInstaller` com `INSTALL_PACKAGES`
  (platform-signed); senão diálogo do sistema via `content://`.
- Checklist de compatibilidade para apps de terceiros:
  `docs/third-party-apks.md`.

## Sentinela (dashcam + app do celular)

RTDB sem Auth — `cars/{carId}` é o bearer secret (128 bits aleatórios,
gerado no pareamento). As rules (`firebase/database.rules.json`) negam
listagem de `cars/` e só liberam R/W dentro do nó do carro.

- WiFi direto; no 4G (CGNAT) o stream WebRTC vai por TURN — Cloudflare
  Calls, key pair gravado uma vez em `config/turn`
  (`firebase/turn-refresh.sh --bootstrap`) e renovado pelo próprio carro
  em `config/ice` no heartbeat.
- `firebase/provision-car.sh` — build + install + pré-seed do carId.

## Acesso ao carro

```
adb connect <ip-do-carro>:5555   # ADB TCP (se habilitado na unidade)
adb shell dumpsys car_service    # mapa completo de propriedades VHAL
adb shell dumpsys media.camera   # => 0 devices (sem Camera2!)
```

## Ecossistema e avisos

- Apps de terceiros da comunidade (SapoDrive `com.ex.auto`,
  `br.com.central.dualdashcam`, GeeKit, etc.) são documentados em
  `docs/com-ex-auto.md` — incluindo o que eles enviam ao próprio backend
  (identificadores do aparelho/XDSN) e a banlist remota por XDSN.
- Nada aqui é afiliado à Geely, ECARX ou aos autores dos apps de
  terceiros. Documentação para interoperabilidade e desenvolvimento.

## Licença

MIT — ver `LICENSE`.
