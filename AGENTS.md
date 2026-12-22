# AGENTS.md — guia do repo `jelly` para agentes

## Layout

- `dashcam/` — Jelly Dashcam (`dev.jelly.dashcam`, Java puro, sem Gradle):
  gravação das 4 câmeras + telemetria + sentinela (RTDB/WebRTC).
  Build: `dashcam/build.sh` → `dashcam/build/jellydashcam.apk`.
- `netprobe/` — Jelly NetProbe (`dev.jelly.netprobe`). Mesmo padrão de build.
- `settings/` — Jelly Settings (`dev.jelly.settings`): ajustes escondidos
  da IHU (volume do bip do sensor de ré via adaptapi ECARX). Mesmo build.
  Mapeamentos em `docs/pdc-volume.md`.
- `store/` — Jelly Store (`dev.jelly.store`): a loja na central. Idem.
- `cockpit/` — Jelly Cockpit (`dev.jelly.cockpit`): dashboard em slots
  com divisor arrastável que hospeda apps instalados via freeform
  multi-window (windowingMode 5) + widgets nativos (telemetria VHAL,
  mídia, launcher). Mesmo build.
- `sentinel/` — app do celular (Flutter, `dev.jelly.sentinel`,
  blocs/cubits + `data/`). Verificar: `cd sentinel && flutter analyze &&
  flutter test`.
- `jelly-app/` — cliente My Geely não-oficial (`dev.jelly.app`): Flutter +
  functions Python + `push-listener/` (TIM → FCM) + `firestore/`.
- `docs/` — documentação da plataforma (framing "como funciona");
  `docs/vhal.md` explica como gerar o mapa VHAL na própria unidade.
- `keys/` — testkey `platform` pública do AOSP (obrigatória pro build).
- `refs/` — submodules de projetos OSS de referência.
- `firebase/` — `database.rules.json` + `turn-refresh.sh` +
  `provision-car.sh`.
- `publish.sh` — publica apps no bucket da loja (ver abaixo).

## Config por instalação (NUNCA commitar valores reais)

Arquivos gitignored — sempre commitar apenas o `*.example`:

| arquivo | conteúdo |
|---|---|
| `dashcam/local.properties` | `RTDB_URL` do seu Firebase |
| `store/local.properties` | `STORE_INDEX_URL` do seu bucket |
| `store.env` | `APPSTORE_GCLOUD_PROJECT` + `APPSTORE_BUCKET` |
| `firebase/firebase.env` | `RTDB_URL` (scripts TURN) |
| `.firebaserc` / `firebase.json` | projeto Firebase real |
| `sentinel/lib/firebase_options.dart` | config Flutter do seu projeto |
| `jelly-app/app/lib/firebase_options.dart` | idem |
| `jelly-app/app/android/app/google-services.json` | idem |

Os `build.sh` geram `gen/dev/jelly/*/LocalConfig.java` a partir do
`local.properties` — sem o arquivo o build sai com placeholder
(o app builda mas não conecta).

## Convenção de commits

- Autor/committer sempre `open-jelly-ev <jelly-mantainer@tutamail.com>`
  (config local do repo).
- Mensagem limpa, sem trailers de ferramenta ("Generated with …",
  "Co-Authored-By …") — ver `git log` para o estilo.
- Nada de dados pessoais ou de instalação no repo: nomes, emails, IDs de
  carro, IPs, URLs reais de backend, tokens. Config real fica nos
  `*.example` com placeholder.
- `git push` só com pedido explícito.

## Publicar apps de carro

1. Bump `android:versionCode` + `versionName` no `AndroidManifest.xml`
   (merge do index deduplica por versionCode — republicar o mesmo vc
   sobrescreve in-place e NÃO aparece como update).
2. `./publish.sh dashcam` (ou `all`) — build → badging `aapt2` →
   `gsutil cp` → merge + upload do `index.json`.
3. `./publish.sh <binario.apk|.apkm>` para apps de terceiros —
   `LABEL="Nome"` sobrescreve o application-label.
4. `./publish.sh reindex` reconstrói `versions[]` do bucket.

## Instalar no carro via adb

`adbd` roda como **root** na IHU. O IP varia (o app publica
`cars/<carId>/status.localIp` no RTDB).

```bash
adb connect <ip>:5555
adb -s <ip>:5555 install -r -g dashcam/build/jellydashcam.apk
adb -s <ip>:5555 shell monkey -p dev.jelly.dashcam \
    -c android.intent.category.LAUNCHER 1
```

## Operacional / debug do sentinela

- RTDB via REST: `<RTDB_URL>/cars/<carId>/` → `command`
  (PUT: `frame`, `stream_start{callId,force}`, `stream_stop`),
  `commandAck`, `status`, `frames/latest`, `clips`, `thumbs`,
  `config/turn`, `config/ice`, `calls/<callId>` (offer/answer/ice).
- TURN (Cloudflare): `firebase/turn-refresh.sh --bootstrap` grava
  `config/turn` + `config/ice`; credenciais via env ou `firebase.env`.
- Logcat útil: tags `GlPipeline`, `SentinelAgent`, `RtcSession`,
  `FrameCapture`, `Rtdb`, `EvsEngineServer`, `IncidentWatch`.
  Transições de props (jolt, intrusão, alarme) viram linhas
  `{"wall","prop","v"}` em `events.jsonl` no diretório dos clips.
  Stack dump: `adb shell kill -3 <pid>` → `/data/anr/trace_00`.
- O ISP da câmera pode morrer em nível de kernel (`deque fail` no log) —
  só recupera desligando e ligando o carro de verdade; reboot da central
  não corta a energia do módulo.
