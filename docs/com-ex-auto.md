# com.ex.auto (EX Sapo Central) — internals

Como o hub privilegiado da comunidade funciona (v3.3.32 / vc1130):
modelo de privilégio, telemetria :47800, licenças e playbooks remotos.

## Privilege model

- Manifest: `android:sharedUserId="android.uid.system"` — runs as system uid.
- Signed with the AOSP testkey => platform-signed under the test-keys build.
- Signature permissions granted: `REBOOT`, `DEVICE_POWER`, `NETWORK_SETTINGS`,
  `OVERRIDE_WIFI_CONFIG`, `TETHER_PRIVILEGED`, `MEDIA_CONTENT_CONTROL`,
  `BIND_APPWIDGET`, `CHANGE_COMPONENT_ENABLED_STATE`, `REAL_GET_TASKS`.
- Car permissions: `CAR_ENERGY`, `CAR_MILEAGE`, `CAR_POWERTRAIN`, `CAR_HVAC`,
  `CAR_EXTERIOR_ENVIRONMENT`, `CAR_CONTROL_AUDIO_VOLUME`,
  `CAR_CONTROL_AUDIO_SETTINGS`, `CONTROL_CAR_WINDOWS`, `CONTROL_CAR_DOORS`,
  `CAR_EXTERIOR_LIGHTS`.
- Third-party: `br.com.central.dualdashcam.permission.CONTROL_REAR_PIP`
  (drives DualDashcam's PiP), `ecarx.oem.permission.OPENAPI_MEDIACENTER_PERMISSION`.

## Main components

- `MainActivity`: settings/tools UI. AVAS toggle goes through vendor
  `CarAudioManager` extensions `getAVASMode`/`setAVASMode(int)` via
  reflection (`t0()`). Preview copies `/system/etc/avas/sound_type_<N>/*.wav`
  to `/data/local/tmp` and plays it.
- `CentralWatchdogService`: keeps the car alive, re-applies tweaks
  (AVAS mute, AEB, gestures, drive/regen) on boot/watchdog events.
- `VhalProviderService`: **TCP :47800 VHAL telemetry server** (below).
- `PhoneSyncService`: advertises :47800 via NSD; phone-companion protocol
  (settings sync, avas_sound upload, etc).
- Floater widgets: DriveRegen, FanSpeed, HvacDirection, Temperature,
  HeatingTest, TempBattPill, media bar, lyrics, timers (overlay windows).
- `ModoOficinaTriggerService`: "Modo Oficina" (workshop mode) trigger.
- `LicenseRenewalReceiver` + `Politica` + `w0/fa`: license tiers
  (free/new/premium/vip/admin mapped to SHA-256 hashes). Binds to a separate
  licensing package `com.ex.sapodrive.licensing`.
- `jh`: a remote **"playbook" dispatcher**. Action names
  (`audio.aplicarSomTrava`, `audio.aplicarSomTravaPersistente`,
  `carplay.ativar`, `rede.ativarConnAdaptor`, `visual.aplicarGestos`,
  `volante.aplicarPatchKeyServer`, ...) are executed from encrypted
  playbooks fetched from the backend — the privileged shell logic is NOT in
  the APK, it is downloaded at runtime.

## VHAL usage

Reflective `CarPropertyManager` get/registerCallback; property IDs are
resolved via `Politica.h(N)` (a remote-configurable property table — the
backend can remap which props are read per tier).

Hard-coded IDs observed:
| ID | name | use |
|---|---|---|
| 289408000/289408001 | GEAR_SELECTION/CURRENT_GEAR | gear letter (P/R/N/D) |
| 289407492 (0x11400204) | PERF_ODOMETER | odometer |
| 289407752 (0x11400308) | RANGE_REMAINING | range |
| 289408269 (0x1140050d) | STEERING_WHEEL_HEAT | heated wheel (per-area writes) |
| 291504644/647/648 | PERF_ODOMETER / PERF_VEHICLE_SPEED(_DISPLAY) | telemetry |
| 354419975 (0x15200507) etc | ZONED_* HVAC | climate widgets (area=75) |
| 557883433 (0x2140a029) | MCU_POWER_SLEEP_MODE | watchdog |
| 557883720/721 | AVASSwitch / AVASVolume | AVAS mute (note: setAVASMode uses CarAudioManager) |

Prop map com nomes: `adb shell dumpsys car_service` (ver `vhal.md`)

## Telemetry API (:47800)

- `VhalProviderService` binds `ServerSocket` on :47800 (NSD-advertised by
  PhoneSyncService).
- Protocol: on connect it dumps trip history (one JSON per line) +
  `{"tripsDone":true}`, then charge history + `{"chargesDone":true}`, then
  streams **NDJSON VHAL events** pushed live.
- Adaptive polling: while gear==8 (Drive) and speed>1, poll interval shrinks
  (default 1s); otherwise 1.5-6s.
- Speed uses `PERF_VEHICLE_SPEED_DISPLAY` (291504648, int /18) with
  `PERF_VEHICLE_SPEED` (float) fallback.

## Backend / privacy

- `https://exsapo-dist.appsdecarro.workers.dev` (Cloudflare Workers):
  `/v1/config`, `/v1/event`, `/v1/aviso-visto`, `/v1/installation-login`,
  `/v{N}/manifest`.
- GitHub raw: `swimapps/CentralEXAuto` (banlist.json, connadaptor*.json,
  geelyautokeyserver-patch.json), `swimapps/Outros` (per-app install
  manifests: dualdashcam.json, eisapo.json, hvacdigital.json, ...).
- **Device identification**: reads `sys.ecarx.xdsn` (`getprop` or
  `/data/property/sys.ecarx.xdsn`) plus recovery name + app version and POSTs
  it to `/v1/event` (ban enforcement, install telemetry). The "exfiltrates to
  Gmail" blog allegation is unverified — confirmed fact: identifying info
  does go to their own backend (workers.dev), and remote `banlist.json` can
  remotely disable the app per XDSN.
- License/playbook blobs: RSA-OAEP (SHA-256) wrapped AES-GCM; playbook
  payload AES-GCM with a SHA-256-derived key.

## AVAS / lock sound

- AVAS wavs live at `/system/etc/avas/sound_type_<N>/*.wav`.
- Lock/AVAS sound replacement and "persistent" variants run through the
  remote playbook (`audio.aplicarSomTravaPersistente`) — implementation not
  shipped in APK; logs reference `MONITOR_BIND_OK` style bind-mount patching
  over /system paths at runtime.
