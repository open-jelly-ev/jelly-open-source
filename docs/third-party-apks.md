# Apps de terceiros na Jelly Store

Binários **não são distribuídos neste repo** (copyright dos respectivos
autores). Cada instalação publica os seus no próprio bucket via
`./publish.sh arquivo.apk|arquivo.apkm`. Este doc registra o que funciona
na IHU629G e o checklist antes de publicar um app novo.

## Checklist de compatibilidade (antes de publicar)

1. `aapt2 dump badging app.apk` — tem `launchable-activity`? Apps "de
   carro" que dependem de host da plataforma (AAOS/MediaBrowserService,
   Android Auto projection) instalam mas não abrem UI.
2. `sdkVersion`/`targetSdk` vs Android 9 (API 28) — minSdk > 28 não
   instala.
3. `native-code` — só ABIs que a IHU tem (arm64-v8a / armeabi-v7a);
   x86-only não instala.
4. `uses-feature`/`uses-permission` — IHU tem pouco hardware: sem
   telefonia, NFC, Bluetooth LE advertising… `uses-feature
   required=true` ausente impede a instalação.
5. Tamanho — central com pouco espaço livre; APKs muito grandes falham.
6. Assinatura — o APK NÃO precisa da platform key (platform key é só
   para apps que pedem permissões signature). Qualquer assinatura
   self-signed funciona; `pm install` aceita.

## Vereditos conhecidos

- **Waze**, **microG (GmsCore)**, **Firefox**, **Spotify TV** — instalam
  e abrem na IHU.
- **Spotify Android Automotive** (`com.spotify.media`, APKMirror) — só
  existe build de Automotive OS (`uses-feature
  android.hardware.type.automotive` implícito + dependência de
  MediaBrowserService host). Instala, mas sem `launchable-activity` não
  aparece/abre. A alternativa é o **Spotify TV**
  (`com.spotify.tv.android`) — UI leanback pensada pra tela grande,
  funciona na IHU.
- **Aurora Store** — minSdk excede API 28 em versões recentes.
- **Fermata Auto** — funciona (media apps sideload); nota: geração de
  `com.google.android.projection.gearhead` requer componentes Google
  que a IHU não tem — usar a build "control"/widgets.

`.apkm` (bundle APKMirror: `base.apk` + `split_config.*.apk`) — o
badging sai do `base.apk` interno e a store (≥ 0.3.0) instala todos os
splits numa sessão só.
