# Como criar seu próprio app para a central do Geely EX2 (IHU629G)

Resumo do que a plataforma permite e de como os apps do ecossistema usam.
Detalhes: `com-ex-auto.md`, `cameras-360.md`,
`vhal.md`.

## 1. Por que funciona: a cadeia de confiança

- A IHU629G roda Android 9 build **test-keys**
  (`GEELY/full_IHU629G/IHU629G:9/PQ2A.190405.003/111:user/test-keys`).
- Isso significa que a **chave de teste pública do AOSP**
  (`platform`/`testkey`, SHA-256 do cert `c8a2e9bc…`) é a chave da plataforma.
  O par `platform.pk8` + `platform.x509.pem` está no AOSP
  (`build/make/target/product/security/`) e em centenas de mirrors.
- Qualquer APK assinado com ela é tratado como *platform-signed*: roda com
  `android.uid.system` (se declarar `sharedUserId`) e recebe permissões
  signature-only (`android.car.permission.*`, `REBOOT`, `NETWORK_SETTINGS`,
  permissões customizadas de outros apps assinados com a mesma chave).

### Assinar seu APK

As chaves já estão no repo: `../keys/platform.pk8` +
`../keys/platform.x509.pem` (baixadas do AOSP, fingerprint conferido:
SHA-256 `C8:A2:E9:BC:CF:59:7C:2F…`).

```
apksigner sign \
  --key keys/platform.pk8 \
  --cert keys/platform.x509.pem \
  --v2-signing-enabled true \
  seu-app.apk
```

No `AndroidManifest.xml`:

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="com.seu.pacote"
    android:sharedUserId="android.uid.system">
```

Depois instale via `adb install` — com ADB TCP habilitado na unidade,
dá pra iterar direto sem pacotes de sistema.

## 2. Ler e escrever propriedades do veículo (VHAL)

O carro expõe ~1741 propriedades via `CarPropertyManager` (lista completa em
`vhal.md`). Todos os apps usam **reflexão** porque a API
`android.car` é `@SystemApi`:

```java
Car car = Car.createCar(context);
Object propMgr = car.getClass()
    .getMethod("getCarManager", String.class)
    .invoke(car, "property");
Integer gear = (Integer) propMgr.getClass()
    .getMethod("getIntProperty", int.class, int.class)
    .invoke(propMgr, 289408001, 0);          // CURRENT_GEAR, area 0
propMgr.getClass()
    .getMethod("setIntProperty", int.class, int.class, int.class)
    .invoke(propMgr, PROP_ID, AREA_ID, value); // escrita
```

Para callbacks: crie um `java.lang.reflect.Proxy` implementando
`android.car.hardware.property.CarPropertyManager$CarPropertyEventListener`
e passe para `registerCallback(listener, propId, 0.0f)` — mesma técnica
que os apps do ecossistema usam para callbacks VHAL.

IDs úteis já mapeados:

| prop | ID (dec) | hex |
|---|---|---|
| CURRENT_GEAR (1=N, 2=R, 4=P, 8=D, ≥16=D+n) | 289408001 | 0x11400401 |
| PERF_ODOMETER | 289407492 | 0x11400204 |
| PERF_VEHICLE_SPEED | 291504647 | 0x11600207 |
| RANGE_REMAINING | 289407752 | 0x11400308 |
| BCM_TURN_LEVER_STATUS (0/1/2 = off/esq/dir) | 557883909 | 0x2140a205 |
| AVASSwitch | 557883720 | 0x2140a148 |
| AVASVolume | 557883721 | 0x2140a149 |
| HVAC ZONED_* (temperatura, fan, defrost…) | 354419712+ | 0x15200500+ |
| DVR_MODE … DVR_* (DVR de fábrica) | 557862917+ | 0x21405005+ |
| AVM_* (câmeras 360: power, display, triggers) | 557862912+ | 0x21405000+ |
| BLIND_CAMERA_SWITCH / RVC_VIEW_DISPLAY_SWITCH | 557883779/80 | 0x2140a183/4 |
| BODY_DOOR_* / BODY_WINDOW_* (travas, vidros, teto) | 557850641+ | 0x21402011+ |

Descobrir mais: `adb shell dumpsys car_service | grep -i <palavra>`.
Permissões necessárias no manifest: `android.car.permission.CAR_*`
conforme a propriedade (ver com-ex-auto.md). Como você assina com
a testkey, todas são concedidas automaticamente.

## 3. Câmeras (dashcam / 360°)

**Não existe Camera2** na unidade (`dumpsys media.camera` → 0 devices).
O caminho é o EVS do vendor, serviço binder `bdstar.render.engine`:

1. `ServiceManager.getService("bdstar.render.engine")` (reflexão).
2. Transações Parcel (implementação de referência em
   `dashcam/src/main/java/dev/jelly/dashcam/EvsBinderClient.java`):
   - TX 1 = open camera (`"avm"`), TX 2 = set preview param.
   - `attachDvrSurface(surface)`: escreve a Surface no Parcel com o binder
     IGBP extraído por `Surface.getBinder()` (ou offset 12 no Parcel).
   - `previewType`: `"avm"` | `"rvc"` | `"dvr"`. Para gravar, `"dvr"`.
3. Entregue uma `Surface` de um `SurfaceTexture` com
   `setDefaultBufferSize(1920, 800)` — o feed chega como mosaico 2x2 das 4
   câmeras (0=esq, 1=dir, 2=frente?, 3=trás; conferir ordem na prática).
4. Para gravar: alimente o quad desejado num `MediaCodec` H.264 com
   `EGL_RECORDABLE_ANDROID`, ou copie a abordagem `EvsGlPipeline` (dewarp por
   intrínsecas por quadrante) para views retas.
5. Confirmação no dispositivo: `/system/etc/automotive/evs_engine/engine_config.json`
   (cameraId `avm`, 5120x800 yuyv raw; previews disponíveis).

Alternativa: controlar o DVR de fábrica via props `DVR_*` (grava para o SD
interno do carro) — menos flexível, mas zero pipeline próprio.

## 4. Interagir com os apps existentes

- **PiP do DualDashcam**: declare
  `<uses-permission android:name="br.com.central.dualdashcam.permission.CONTROL_REAR_PIP"/>`
  e envie `startService` com action
  `br.com.central.dualdashcam.action.SHOW_REAR_PIP` / `HIDE_REAR_PIP` —
  funciona porque ambos são assinados com a testkey.
- **Telemetria do com.ex.auto**: TCP `127.0.0.1:47800` (ou IP da unidade) —
  stream NDJSON com trips, cargas e eventos VHAL ao vivo. Se o app do Sapo
  estiver instalado, seu app pode apenas consumir esse stream.

## 5. Áudio / AVAS / sons

- Mute/tipo do AVAS: métodos de vendor em `CarAudioManager`
  (`getAVASMode`, `setAVASMode(int)`) via reflexão, ou props
  `AVASSwitch`/`AVASVolume`.
- Arquivos do AVAS em `/system/etc/avas/sound_type_<N>/*.wav`
  (som customizado = bind-mount sobre esse diretório — app roda como system
  mas /system pode ser read-only; os apps do Sapo resolvem isso via scripts
  remotos; você pode fazer bind mount via `su`/`init` script ou… verificar
  se `adb remount`/overlay funciona — investigar).

## 6. Overlays e UI flutuante

Os floaters usam `WindowManager` com type 2038
(`TYPE_APPLICATION_OVERLAY` na prática nesse build) + `SYSTEM_ALERT_WINDOW`
(concedida por padrão para apps platform-signed).

## 7. Checklist de instalação

0. **Atalho: você já tem root.** `ro.secure=0` → `adb shell` já é
   `uid=0(root)` (contexto SELinux `u:r:su:s0`). Para prototipar dá pra
   inspecionar o `EvsEngineServer`, `setprop`, ler `/data/property/*` etc.
   sem app nenhum.
1. `adb connect <car-ip>:5555`
2. Assinar APK com platform.pk8/x509.pem (v2).
3. `adb install seu-app.apk` — com `sharedUserId="android.uid.system"` só
   instala se assinado com a chave da plataforma.
4. Permissões signature são concedidas no install; `CAR_*` dependem do
   sharedUserId/system.

## 8. Avisos

- Tudo isso depende do build `test-keys` — se a Geely trocar para
  release-keys numa atualização OTA, esse caminho fecha.
- Escrever props `DRIVE_*`/`ADAS_*` altera comportamento do veículo; validar
  valores e areas no `dumpsys` antes (min/max e config estão no dump).
- O DVR/EVS é compartilhado com o sistema de fábrica (app AVM nativo,
  marcha à ré). Respeitar prioridades — o DualDashcam esconde o PiP quando a
  ré é engatada justamente para não brigar com o app nativo.
