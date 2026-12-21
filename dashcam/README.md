# Jelly Dashcam (app próprio)

Dashcam para a central IHU629G do Geely EX2: grava o mosaico 1920×800 das 4
câmeras surround (frente/traseira/laterais) + telemetria em sidecar JSONL
(velocidade, marcha, ignição, seta, odômetro, GPS).

Sem Gradle — build manual via `build.sh` (aapt2 → javac → d8 → zipalign →
apksigner), assinado com a testkey platform do AOSP em `../keys/`
(a central é build `test-keys`, então o APK vira platform-signed:
`android.uid.system` + permissões signature).

## Como funciona

```
bdstar.render.engine ──(mosaico 1920x800)──> SurfaceTexture OES
        │                                        │
        │                              GlPipeline (EGL14, passthrough)
        │                                        │
        │            ┌───────────────────────────┼───────────────────┐
        │            ▼                           ▼                   ▼
        │     input Surface               SurfaceView           (futuro:
        │     MediaCodec H.264            (preview UI)          dewarp 4ch)
        │            │
        │            ▼
        │     MediaMuxer → clip_*.mp4 (3 min)
        │
TelemetryLogger (1 Hz) → clip_*.jsonl: kmh, gear, ign, turn, odo, lat/lon/acc
```

- `EvsBinderClient`: transações Parcel cruas no serviço nativo
  `bdstar.render.engine` (tx1 `openCamera`, tx2 `setPreviewParam` com binder
  IGraphicBufferProducer + cstrings `previewType`/`cameraId`). Portado do
  DualDashcam — ver `docs/cameras-360.md`.
- `CarProps`: `android.car.Car`/`CarPropertyManager` por reflexão — **somente
  leituras**. Props em `../docs/vhal.md`.
- Rotação: apaga o clip mais antigo quando o total passa do cap (padrão 10 GB,
  configurável na UI; ~2h45m a 8 Mbps).
- Autostart: `BootReceiver` (BOOT_COMPLETED) → `RecorderService` foreground.
  `android:persistent=true` + `sharedUserId=android.uid.system` → o sistema
  ressuscita o app se morrer.
- Watchdog: se o feed parar >6 s, recria a SurfaceTexture e reanexa.

## Sentinela (câmeras no celular)

O `SentinelAgent` sobe junto com o `RecorderService` e escuta comandos no
Firebase RTDB via REST puro (HttpURLConnection + SSE — sem SDK e sem Play
Services, que não existem na central). Layout:

```
cars/{carId}/status        {net, ts, feedAlive, streaming}   (carro, 30s)
cars/{carId}/command       {id, ts, type, callId?, force?}   (celular)
cars/{carId}/commandAck    {id, result, detail, ts}          (carro)
cars/{carId}/frames/latest {b64, ts, net}                    (carro)
cars/{carId}/calls/{callId}/{offer,answer,ice/{car,phone}}   (WebRTC)
cars/{carId}/config/ice    [{urls,username?,credential?}]    (TURN opcional)
cars/{carId}/clips/{base}  {file,ts,size,sha256,lat?,lon?,durMs,locked}
cars/{carId}/thumbs/{base} {b64, ts}                         (thumb 320px)
cars/{carId}/incidents/{ts} {ts, reason}                     (auto-lock)
```

`status` também carrega `localIp` + `httpPort` (galeria, abaixo).

- Comandos: `frame` (JPEG do mosaico → base64 no RTDB), `stream_start`
  (WebRTC — celular cria a offer, carro responde; ICE via RTDB),
  `stream_stop`, `clip_lock` (`{base, locked}` — trava/destrava o clip
  contra a rotação e republica `clips/{base}.locked`). Em 4G (`tbox0`),
  stream só com `force=true`.
- `carId` = 128 bits aleatórios gerados no primeiro boot (SharedPrefs) e
  mostrado na UI do app — é o código de pareamento e o bearer secret:
  as rules negam listagem de `cars/`, só `cars/{carId}` é acessível.
- Sem Firebase Auth/Storage: projeto Spark não provisiona Identity
  Platform via API e o JPEG cabe num nó do RTDB (<16 MB).
- WebRTC: AAR `io.getstream:stream-webrtc-android:1.3.10` baixado no
  `build.sh` (pin + sha256) — `RtcCapturer` renderiza o mosaico na
  SurfaceTexture do `SurfaceTextureHelper` (zero-copy, overlay incluso).
- App do celular em `../sentinel/` (Flutter). Sem WiFi o 4G entra CGNAT:
  credencial TURN em
  `cars/{carId}/config/ice` — `firebase/turn-refresh.sh --bootstrap`
  grava a key pair do Cloudflare em `config/turn` UMA vez e o carro
  auto-renova `config/ice` no heartbeat (credencial TTL 24h). Alternativa
  sem rotação: Open Relay (20 GB/mês grátis, credencial estática) ou
  coturn próprio.
- Só funciona com a central acordada — `tbox0` cai quando ela dorme.

## Galeria (clips no celular)

O `ClipIndex` varre o ClipStore a cada clip fechado (chamado pelo
`RecorderService`) e publica metadados+thumbnail no RTDB — a lista e os
thumbs funcionam inclusive no 4G (poucos KB por clip):

- `clips/{base}`: sha256 (verificação/transferido), primeiro fix GPS do
  `.jsonl` (filtro futuro por localização), `durMs` e `locked` (clip
  travado contra rotação — ver "Clips travados"). Chave = basename sem
  `.mp4` (pontos são ilegais em chave RTDB); `file` guarda o nome real.
- `thumbs/{base}`: JPEG 320px via `MediaMetadataRetriever`, cacheado em
  `.index/` junto com `clips-index.json` (sha256 só recomputa se o
  arquivo mudar).

O download do MP4 NUNCA sai pelo RTDB/4G: o `ClipHttpServer` escuta a
:8765 só na LAN, gated pelo path `/c/{carId}/` — `GET ping` (o app testa
alcançabilidade antes de liberar "Transferir"), `GET meta`, e
`GET clip/{file}` com `Range`. Pelo 4G o IP privado simplesmente não
responde (CGNAT) — o gate de quota é físico, não de UI. App do celular: `../sentinel/`
(Flutter).

## Clips travados

Um clip travado tem um marker sidecar `{base}.lock` (arquivo vazio) ao lado
do `.mp4`/`.jsonl` — a trava sobrevive a reboot e é a fonte da verdade
(`clips/{base}.locked` no RTDB é só a projeção dela).

- **Como travar**: chips "1min/5min/15min" na UI do carro travam todo clip
  cujo intervalo [início do nome, lastModified] toca a janela (o clip em
  gravação entra — então "1min" pega o atual + o anterior se ele acabou de
  fechar); botão "Clips" abre o histórico com toggle individual; no celular,
  o cadeado na aba "No carro" manda o comando `clip_lock` pelo RTDB
  (funciona até no 4G).
- **Rotação**: `enforceCap` nunca apaga travados, mas eles seguem contando
  no cap — os destravados mais antigos rotacionam primeiro; se só restarem
  travados acima do cap, nada é apagado. A UI mostra um banner âmbar quando
  os travados passam de 15% do cap.
- **Exclusão manual**: nenhum caminho do app deleta clips (a rotação é a
  única; `ClipHttpServer` é GET-only). Requisito para qualquer futura
  UI/comando de delete: recusar clip travado (`ClipStore.isLocked`) — a
  trava só sai por destrava explícita.
- `.lock` órfãos (mp4 apagado via adb, por exemplo) são limpos no
  `enforceCap` junto com `.jsonl` órfãos.

## Auto-lock por incidente

O `IncidentWatch` (thread própria, 1 Hz, só leituras VHAL) vigia um grupo
de props e trava a janela `[T-autolock_pre_s, T+autolock_post_s]` (padrão
2min antes + 2min depois, configurável em prefs). Trava imediata em
`[T-pre, agora]` + post-lock agendado em `T+post`; o incidente fica em
`pending_incidents` (prefs) até o post-lock rodar — sobrevive a restart.
Cada incidente vai para `cars/{carId}/incidents/{ts}` no RTDB.

- **Auto-lock já ligado** (`autolock_enabled`, toggle na UI): borda
  0→≠0 em `ADAS_EMERGENCY_RECORD_REQ`, `ACU_CRASHOUTPUTSTS` e
  `DRIVE_RADAR_CRASH_OUTPUT_STATE`.
- **Observe-only com flag** (calibrar antes de ligar): tranco via
  `ESP_LAT_LONG_ACCEL` (`ev_jolt_autolock` + `jolt_ms2`, default 8 m/s²) e
  intrusão porta/capô/malas com carro travado (`ev_intrusion_autolock`).
- **Só log**: `SRS_CRASH_OUTPUT_STATUS_CHECK_SUM` (checksum volátil),
  `BMSH_FIRE_ALARM`, `DVR_EMERGENCY_COMMAND`, `*_ANTITHEFT_SET_RESP`,
  `PEPS_WARNING_STOP_EMERGENCY`.
- **Calibração**: toda transição de prop observada vira uma linha
  `{"wall","prop","v"}` em `events.jsonl` no diretório dos clips — dispare
  o alarme/sacuda o carro e veja o que mudou antes de ligar as flags.
  Cooldown de 10min por fonte evita re-trava em sinal contínuo.
- **Limitação**: com a central dormindo (carro desligado) o watch não roda
  — incidente em carro desligado não gera vídeo nem trava.

## Build

```bash
cd dashcam && ./build.sh
```

Requisitos: Android SDK (`~/Library/Android/sdk` com build-tools + platform) e
JDK (homebrew openjdk ou JBR do Android Studio). Chaves em
`../keys/platform.pk8` + `platform.x509.pem`.

## Instalar / operar no carro

```bash
adb connect <car-ip>:5555
adb install -r -g dashcam/build/jellydashcam.apk
adb shell monkey -p dev.jelly.dashcam -c android.intent.category.LAUNCHER 1

# clips
adb shell ls -lh /sdcard/Download/jellydashcam/
adb pull /sdcard/Download/jellydashcam/clip_20260201_153012.mp4
adb pull /sdcard/Download/jellydashcam/clip_20260201_153012.jsonl

# logs
adb logcat -s RecorderService EvsBinderClient GlPipeline CarProps Encoder
```

## Limitações conhecidas (v1)

- Grava o **mosaico 2×2** (1920×800) em vez de 4 canais dewarpados. O dewarp por
  quadrante (intrínsecas `uIntr0-3`/`uDist0-3`) está documentado em
  `docs/cameras-360.md` para uma v2.
- GPS depende do provider `gps` da central; o app tenta ligar `location_mode`
  via WRITE_SECURE_SETTINGS (platform-signed).
- Gating por ignição não implementado (registra enquanto a central está ligada;
  a central só liga com o carro acordado). `IGNITION_STATE` já é logado.
