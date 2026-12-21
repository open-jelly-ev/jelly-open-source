# com.geely.android.intl v2.0.5 — internals do app oficial internacional

App oficial internacional da Geely (EX2 "E22H"/"E22H-G").
APK: base + splits, ~52MB classes.dex.

Este doc cobre a proteção, identidade e arquitetura de canais.
APIs em `api.md`.

## Proteção: Kiwivm (Kiwisec)

- `StubApplication` = `com.kiwivm.security.StubApplication` — dex real
  fica empacotado e é desempacotado para `files/.jiagu/classes*.dex`
  em runtime.
- `lib/arm64-v8a/libwhite-box.so`, `libKwProtectSDK.so`,
  `libiwallca.so` (iwall = CA/cert mgmt), `libquicclient-jni.so`.
- **Rebuild do dex quebra o app** (`ClassNotFoundException`) — o
  payload criptografado mora dentro do classes.dex.
- **Re-sign quebra o canal TSP**: APK original só reassinado roda e
  loga, mas o TSP SDK falha em `initConfig` — a config decriptada do
  whitebox é atrelada à assinatura. Só o APK **intocado** (assinatura
  Geely) sobe o canal do carro. Consequência: o canal TSP não é
  interceptável por proxy convencional — mTLS + CA privada do SDK.

## Config do TSP SDK (decriptada do whitebox, vista no logcat tag `other`)

```json
{"appid":"<redacted>","baseurl":"https://apis.ecloudeu.com",
 "deviceType":"mobile","env":"production","isHttpsMutualAuth":true,
 "language":"en_US","mobileId":[bytes],
 "operator":"geely",
 "signSecret":"<redacted>",
 "signVersion":"<redacted>"}
```

- `operator` = `"geely"` hardcoded no whitebox — **não** vem do SIM.
  (Cliente community geely-connect usa header `X-OPERATOR-CODE: geely`.)
- `baseurl` EU é o default; `MultiAreaTools.initNetworkConfig` reescreve
  por `OverseaTspInfo(serviceRegion=NA, tspCode=TSP_NAA)` → NA usa
  `apis.ecloudus.com`.
- Um segundo init logou `signSecret=&lt;redacted&gt;`
  (rotacionado?).

## Canais de rede

| Canal | Host | Transporte | MITM? |
|---|---|---|---|
| Auth/REST | `access-app-global.geely.com`, `m-lcmsam-us.geely.com` | HTTPS OkHttp (honra proxy) | sim (system CA) |
| Captcha | `captcha4.geely.com` (GeeTest gt4) | WebView | sim |
| Cert provisioning | `api.ecloudus.com` `/auth/cert/{info,file}` | HTTPS | sim |
| **TSP car control** | `apis.ecloudus.com` | **mTLS + CA privada** (stack própria do SDK, honra proxy mas não a CA do sistema) | **não** — passthrough |
| Telemetria ECARX | `applog-api.ecloudus.com/ecarx-terminal-service/` | HTTPS | sim |
| Telemetria app/logs | `us1-openway.guance.com` (DataFlux RUM) | HTTPS | sim — **narra tudo** |
| Push/IM | Tencent IM sdkappid `<sdkappid>`, `imAccid=os_api_<userId>` | **TCP crua :9971** (`43.x.x.x`) — bypassa HTTP proxy | n/a |

- O servidor `access-app-global.geely.com` exige **legacy TLS
  renegotiation** (postura TLS antiga no servidor de auth).
- `apis.ecloudus.com` apresenta cadeia de **CA privada** e exige
  client cert — cobertura bidirecional.

## mTLS cert provisioning

Fluxo (visível em claro no MITM, pois vai por OkHttp comum):

1. `POST api.ecloudus.com/auth/cert/info` → 200 (metadados)
2. `POST api.ecloudus.com/auth/cert/file` → 200, ~1.4k (cert)
3. App: `generateCSR userid: <id>` → `importCert` → `getSSLContext`
   (`PKI: fullChain: 5` no logcat a cada handshake)

Identidades com cert próprio: `2<userId>` (usuário, ex.
`215XXXXXXXXXXXXX`) e `2<tspUserId>` (veículo/TSP, ex.
`2500XXXXXX`).

Material fica em `files/svkd/` (~30 blobs de 300B–1.6KB, formato
binário `0131 300c <len> <nome>` — chaves `signCert`, `pubCsr`).
Acessível apenas com leitura privilegiada do filesystem do device.

Extra: `files/logan_cache/logan.mmap2` = Logan (Meituan) — header
plaintext `{"logan_version":3,"file":"NA---production---mobilelog_android_geely---2.0---..."}`
+ corpo AES+deflate; chave está no código (não extraída ainda).

## Telemetria Guance = canal de ouro

O app exfiltra seus próprios logs de debug para
`us1-openway.guance.com/v1/write/logging` (influx line protocol,
`df_rum_android_log`). **Passa pelo proxy** → cada comando TSP é
narrado com request params completos, sessionId, resultado e push
de retorno. Bodies em UTF-8 (decodificar como latin1→utf8).

`module = CarControl, tag = CarControlCmd` → params JSON do comando;
`tag = 车辆状态:SegmentN` → dump PlatformVehicleStatus inteiro;
`tag = PushMessageHandler` → Ge_PushBody recebido via TIM.

## Bugs reais do app (confirmados)

1. **Re-sign**: documentado acima.
2. **AC "desligar"**: `EnvClimateParam(cmdType=START)` — a UI manda
   START quando o AC já está ligado (deveria ser STOP, ou o toggle
   confunde estado). Carro responde `operationResult=2`
   ("Falha na execução").
3. **State-gating opaco**: comandos falham `operationResult=2`
   conforme estado do carro (localizar falha com porta aberta; AC
   falhou 3× e depois funcionou com o carro carregando).
4. SEM bug do SIM — revisado: `operator` é `"geely"` do whitebox.
   (A falha original do Pixel era a mesma do re-sign, não SIM.)

## Misc

- Assets por modelo: `assets/e22h/` (renders/status webp),
  `car_control_config.json` (features por série),
  `ft_mcc_mnc_mini.json` (MCC+MNC → nome de operadora, UI).
- `network_security.xml` próprio (system-only).
- Login: `EmailCodeLoginActivity` — OTP por e-mail + GeeTest slider.
- Guance também vaza tokens internos (`UserInfo(token=...)`) e o
  `getAuthCode` usado no TSP login.
