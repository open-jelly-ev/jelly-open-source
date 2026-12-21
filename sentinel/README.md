# Jelly Sentinel — app do celular (Flutter)

Cliente do sentinela da dashcam Geely EX2 (companion do app `../dashcam/`).

## Abas

- **Ao vivo**: status do carro (heartbeat RTDB), frame JPEG sob demanda e
  stream WebRTC. WiFi direto; no 4G um modal avisa do consumo e a sessão
  vai pelo TURN (Cloudflare, renovado pelo próprio carro em `config/ice`).
- **Galeria**:
  - *No carro*: clips publicados pelo `ClipIndex` (`clips/{base}` +
    `thumbs/{base}`) — lista e thumbnails funcionam inclusive via 4G.
    Selecione vários e transfira — só habilita com o carro em WiFi e o
    `ping` no `ClipHttpServer` (`status.localIp:httpPort`) respondendo;
    no 4G/CGNAT a LAN do carro é inalcançável por construção.
  - *No celular*: MP4s transferidos no storage interno do app, com play,
    exportar (share sheet) e apagar. O checkmark na aba do carro vem da
    comparação do `sha256` remoto com o índice local.

## Convenções

Convenção do projeto: `flutter_bloc` (Cubits), camada
`data/` (repositories) → `bloc` → `ui`, `equatable`, `flutter_lints`
(`prefer_single_quotes`, `unawaited_futures`).

## Protocolo RTDB

Sem Auth — `cars/{carId}` é o bearer secret (ver `../dashcam/README.md`):

- `status` ← `{net,ts,feedAlive,streaming,localIp,httpPort}`
- `command`/`commandAck` — frame, stream_start(force), stream_stop
- `frames/latest` ← `{b64,ts}`
- `calls/{callId}` — offer/answer/ice/{car,phone}/connected (WebRTC)
- `config/ice` — ICE servers extras (TURN, renovado pelo carro)
- `clips/{base}` ← `{file,ts,size,sha256,lat?,lon?,durMs,locked}`
- `thumbs/{base}` ← `{b64,ts}` (JPEG 320px)

`base` = basename do clip sem `.mp4` (pontos são ilegais em chave RTDB).

## Build

```bash
flutter pub get
flutter analyze && flutter test
flutter build apk          # ou `flutter run` com o aparelho no adb
```

O app Android (`dev.jelly.sentinel`) está registrado no Firebase
(`lib/firebase_options.dart` carrega as keys; sem google-services.json —
as opções são passadas programaticamente).
