# Jelly Cockpit (app próprio)

Dashboard de painéis para a central IHU629G do Geely EX2: rail lateral
(relógio, bateria, atalhos) + 1–3 slots lado a lado com divisor
arrastável. Cada slot recebe um **widget nativo** (telemetria do carro,
mídia, launcher de apps) ou **hospeda um app instalado** numa janela
freeform posicionada exatamente sobre o slot.

Sem Gradle — build manual via `build.sh` (aapt2 → javac → d8 → zipalign →
apksigner), assinado com a testkey platform do AOSP em `../keys/`
(a central é build `test-keys`, então o APK vira platform-signed:
`android.uid.system` + permissões signature).

## Como funciona

```
rail 56dp          PanelLayout (1–3 PanelHost + divisores)
┌────────┐  ┌──────────────┬────┬──────────────┬────┬──────────────┐
│ relógio│  │  PanelHost   │ ▏▏ │  PanelHost   │ ▏▏ │  PanelHost   │
│ bateria│  │ widget nativo│div │ widget nativo│div │ app hospedado│
│ Painéis│  │  (Carro)     │iso │  (Música)    │ror │ (placeholder)│
│ + Slot │  └──────────────┴────┴──────────────┴────┴──────────────┘
│ Presets│         ▲ task freeform (windowingMode 5) cobre o slot
│ boot   │         com o app real por cima do placeholder
└────────┘
```

- **Freeform multi-window (Android 9, feature stock do framework)**:
  `FreeformTasks.ensureFreeform` grava `enable_freeform_support=1` (e
  `force_resizable_activities=1`) em Settings.Global; o launch é
  `am start -n pkg/.Activity --windowingMode 5`; a task é rastreada por
  `getRunningTasks` (baseIntent, perm `REAL_GET_TASKS`), posicionada por
  `am task resize <id> L T R B` e fechada por `am task remove` — tudo com
  fallback reflexivo no `IActivityManager` (`resizeTask`,
  `moveTaskToStack(taskId, 2, true)`, `removeTask`) porque os comandos
  `am` podem divergir nesse build.
- **CockpitService** (foreground, notificação IMPORTANCE_MIN): loop de 2s
  que compara `pkg → rect` desejado (informado pela MainActivity via
  `HostedProvider`) com o estado real — relança task morta, redimensiona
  quando o divisor move e fecha task cujo slot foi esvaziado.
- **Painel Carro**: `CarProps` (enxuto do dashcam) lê VHAL por reflexão —
  velocidade, marcha (bitmask 1=N/2=R/4=P/8=D), autonomia, bateria e
  odômetro. Props de autonomia/bateria são candidatos AOSP ainda não
  validados na unidade → caem em "—" se lerem null.
- **Painel Música**: `MediaSessionManager.getActiveSessions` +
  `MediaController` (metadata, capa, prev/play/next). O notification
  listener (`MusicNotificationListener`) é self-habilitado pelo service
  via `WRITE_SECURE_SETTINGS` em `enabled_notification_listeners`,
  preservando as entradas existentes.
- **Painel Apps**: grade launcher (`queryIntentActivities` MAIN/LAUNCHER)
  — toque abre o app em tela cheia.
- **Picker** (`PanelPickerSheet`): long-press num slot ou "+" em slot
  vazio abre a sheet com seções "Widgets" e "Apps instalados".
- **ConfigStore**: layout (slots {tipo, ref, peso}), presets nomeados e a
  flag "abrir ao ligar" em SharedPreferences/JSON. `BootReceiver`
  (BOOT_COMPLETED) sobe o service e, se marcado, abre a MainActivity.

## Build

```bash
cd cockpit && ./build.sh
```

Requisitos: Android SDK (`~/Library/Android/sdk` com build-tools +
platform), JDK (homebrew openjdk ou JBR do Android Studio) e as chaves em
`../keys/platform.pk8` + `platform.x509.pem`.

## Instalar / operar no carro

```bash
adb connect <car-ip>:5555
adb install -r -g cockpit/build/jellycockpit.apk
adb shell monkey -p dev.jelly.cockpit -c android.intent.category.LAUNCHER 1

# verificar freeform + bounds das tasks hospedadas
adb shell settings get global enable_freeform_support   # esperado: 1
adb shell dumpsys activity activities | grep -i freeform

# logs
adb logcat -s Cockpit CarProps
```

## Limitações conhecidas (v1)

- Apps que não redimensionam bem em freeform ficam limitados ao rect do
  slot — o watchdog reaplica bounds, mas o conteúdo interno é do app.
- Props de autonomia/bateria (`RANGE_REMAINING`, `EV_BATTERY_LEVEL`,
  `FUEL_LEVEL`) ainda não foram validadas na unidade — mostram "—" até
  calibração via `dumpsys car_service` (ver `../docs/vhal.md`).
- A janela hospedada é uma task real: foco/toque vão direto para o app
  hospedado; o placeholder do slot não é interativo enquanto a task está
  no lugar.
- O watchdog de tasks depende do `HostedProvider` da MainActivity: sem a
  activity aberta (boot sem "abrir ao ligar", ou após voltar), task morta
  não é relançada nem task órfã é fechada.
