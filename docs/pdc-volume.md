# Volume do bip do sensor de ré (PDC) — mapeamento

Meta: reduzir o bip de ré (~90 dB medidos) no EX2 (IHU629G, Flyme Auto /
ECARX sobre Android 9, test-keys). Bip é gerado/mixado no MCU/DSP — não há
bus de radar no `audio_policy_configuration` (só media/system/phone/tts/
navi/avas). Fontes: `AdapterAPI`/`AdapterAPIImpl` (a biblioteca ECARX que
os apps acessam por reflexão), `vhal.md`,
`GeelyAutoSettings.apk` (strings) e `dumpsys audio` ao vivo.

## Entry point do adaptapi

```java
ICar car = com.ecarx.xui.adaptapi.car.Car.create(context); // instancia CarImpl
((CarImpl) car).connect();        // público no impl, não na interface
ICarFunction fn = car.getICarFunction();
fn.isFunctionSupported(funcId);           // -> FunctionStatus active/…
fn.getSupportedFunctionZones(funcId);     // -> int[]
fn.getSupportedFunctionValue(funcId);     // -> int[]
fn.getFunctionValue(funcId, zone);        // -> int
fn.setFunctionValue(funcId, zone, val);   // -> boolean
fn.registerFunctionValueWatcher(int[], IFunctionValueWatcher);
```

Permissões `com.ecarx.sdk.adaptapi.service.permission.READ`/`WRITE`:
signature-level, declaradas por `com.ecarx.eas.carservice` (signer
b4addb29 = testkey AOSP). Apps nossos assinam com `keys/platform.*`
→ perms concedidas no manifest.

## Alavancas de volume (função → caminho real)

| Função | ID (dec/hex) | Valores func | Caminho no impl |
|---|---|---|---|
| `SETTING_FUNC_PARK_ASSIST_SYS_VOLUME` | 537723392 / 0x200d0200 | OFF=0 LOW=537723393 MID=…394 HIGH=…395 → prop 0/1/2 | SoundModule → super → `setIntProperty(537723392, zone, 0..2)` |
| `SETTING_FUNC_PDC_WARNING_VOLUME` (IADAS) | 671416576 / 0x28050100 | OFF=0 LOW=…577 MID=…578 HIGH=…579 | ADASModule — **sem mapeamento de prop** (cai no default: prop = id da função, provável no-op) |
| `PAS_FUNC_RCTA_WARNING_VOLUME` | 587531520 / 0x23050500 | LOW=587531521 MID=…522 HIGH=…523 → 1/2/3 | SoundModule → `CarAudioManager.setVehicleAlarmLevel(1..3)` — chamada real no car audio service; read-back `getVehicleAlarmLevel()`; status `isVehicleAlarmSupported()` |
| `SETTING_FUNC_SOUND_WARNING_VOLUME` | 538771712 / 0x201d0100 | LOW=538771713 MID=…714 HIGH=…715 → 1/2/3 | SoundModule → `setIntProperty(538771712, zone, 1..3)` |
| `SETTING_FUNC_PDC_MUTE_SWITCH` | 540038912 / 0x20305700 | switch (encoding a validar) | **não suportado neste carro** (logcat: "this functionId is not supported") |
| `PAS_FUNC_PDC_VOLUMES_SWITCH` | 588294912 / 0x2310ab00 | switch | **não suportado neste carro** |
| `SETTING_FUNC_PDC_SWITCH` | 537264896 / 0x200606e8 | write 0/1 → prop 1 (**não desliga**, só ativa) | ADASModule → `PARKING_AUXILIARY_SWITCH` **0x2140a151** (prop real do dump); prop→func: 0/5/6→off, 1/2/3/4/7→on |

Outros candidatos diretos (não adaptapi):
- `CarAudioManager.setVehicleAlarmLevel(1|2|3)` reflexivo
  (`getCarManager("audio")` — mesmo destino do PAS_FUNC_RCTA_WARNING_VOLUME).
- VHAL: `PDC_VOLUME_REQUEST` 0x2140a182, `PDC_UART_REQUEST` 0x2140a181,
  `PCP_VOLUME_MUTE/STATUS/ADJUST/MUTE_SET` 0x2140904b–4e,
  `BODY_ALARM_VOLUME_SET` 0x214020ae, `MCU_DSP_VOLUME_CTR` 0x21404526,
  `AVASVolume` 0x2140a149.
- `Settings.Global audio_alarm_level` (hoje 2) → índice de
  `Volume_Level="10,19,25"` em `/vendor/etc/audio_config.xml`
  (`AlarmDefaultLevel`, `RadarDuckVolume=3`).
- `Settings.System volume_radar=16` (0..39, `volume_radar_bus=1`) —
  STREAM_RADAR do CarAudioService; provavelmente não alimenta o beep
  (sem bus na policy), mas index 16/39 num amp de 4 alto-falantes pode
  explicar os 90 dB.
- props: `radar_volume_level` (19048899 = 0x012aa3c3?), `audio.sys.radar_on`,
  `persist.radar.type=1`, `radar.warning.switch`.

## UI nativa correspondente

`GeelyAutoSettings.apk` tem a linha "Volume do Alarme de Radar"
(`adas_spv_pdc_volume_title`, LOW/MID/HIGH) + PDC switch, gated por
`VEHICLE_RADAR_CONFIGURATION` — nesta versão a opção não aparece.
O botão `pdc_btn_voice_off` da tela de ré (OneOSAvmApp) é só mute da
sessão. Binder privado do AVM expõe `TRANSACTION_get/setWarnVolume`,
`get/setWarnVolumeLevel`, `getSupportWarnVolumeLevel`, `setRaDarVolume`,
`setWarnSound`, `onRadarVolumeChanged` (interface não mapeada ainda).

## Estado do teste

App `settings/` (`dev.jelly.settings`, "Jelly Settings") escreve as 4
alavancas de volume de uma vez no controle segmentado + mudo + PDC switch +
escrita VHAL experimental + `audio_alarm_level`. O painel de diagnóstico
mostra `isFunctionSupported`/zonas/valores suportados/read-back e props
VHAL.

**Rodado no carro (IHU dormindo, car service vivo) — 2026-12-11:**
- adaptapi conecta sem SecurityException: `CarFunctionImpl` + property
  manager + `CarAudioManager` sobem no processo.
- Read-back real: `PAS_FUNC_RCTA_WARNING_VOLUME` = 587531522 →
  `getVehicleAlarmLevel()=2` (MEDIO atual).
- `SETTING_FUNC_PDC_SWITCH` → prop `PARKING_AUXILIARY_SWITCH` = 1.
- **Não suportados neste carro**: `PDC_MUTE_SWITCH` (0x20305700),
  `PDC_VOLUMES_SWITCH` (0x2310ab00), `PDC_SHOW` (0x23110f00).
- Suportados (sem erro de suporte no log): PAS_VOL, PDC_WARN_VOL,
  RCTA_WARNING_VOLUME, SOUND_WARNING_VOLUME, PDC_SWITCH — mas
  `getSupportedFunctionValue` falha em PAS_VOL/PDC_WARN/SOUND_WARN
  ("convert function to propId error", sem mapeamento de prop).
- Gotcha: `connect()` é async — chamar `ICarFunction` antes do binder
  falha com "do you connect the car service??". Fix: poll
  `VehicleSignalManager.getInstance(ctx).isConnected()` (público).

**Teste A/B no carro (2026-12-11) — ALAVANCA CONFIRMADA:**
- `CarAudioManager.setVehicleAlarmLevel` controla o bip de ré.
  HAL loga `halsetVehicleAlarmLevel volume = -37` (nível 1) e `-26`
  (nível 3 = fábrica, ensurdecedor).
- Direto aceita só 1..3 — `setVehicleAlarmLevel(0)` é ignorado pelo
  serviço. **Nível 0 entra via `Settings.Global audio_alarm_level=0`**
  (mesmo knob; `getVehicleAlarmLevel()` lê 0 após o notify).
- Remap aplicado no app: Desligado/Baixo=0, Médio=1, Alto=3.
- `PARK_ASSIST_SYS_VOLUME`/`PDC_WARNING_VOLUME`/`SOUND_WARNING_VOLUME`
  escrevem sem erro mas como prop própria (sem mapeamento) — read-back
  `-2147483648` (sem valor); provável no-op.
- Bug encontrado: `buildUi()` sem `setContentView()` → tela branca
  (app rodava, só não renderizava). Corrigido no vc4.
