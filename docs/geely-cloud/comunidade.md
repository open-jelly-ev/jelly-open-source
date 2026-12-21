# Projetos community — Geely Global/International API

Clientes não-oficiais que já implementam o protocolo TSP documentado
aqui. Servem de referência para o app Flutter e de
cross-validation do mapa (`api.md`).

## O ecossistema (cuidado: são apps/backends DIFERENTES)

| App | Pacote | Backend | Nota |
|---|---|---|---|
| **Geely International** (o nosso) | `com.geely.android.intl` | `apis.ecloud{us,eu,kr}.com` mTLS | SDK TSP da ECARX, TIM push, Kiwivm |
| Geely Global (EU/AU/SEA) | `com.geely.global` | `apis.ecloudeu.com` + `tsp-geely-api(s)-<reg>.xcloudsvc.com` | app mais novo, 5 chaves de assinatura por região |
| Geely EM (Zeekr) | novo backend | experimental | EX2 australiano na plataforma EM |
| 吉利银河 Galaxy (China) | outro | `galaxy-user-api.geely.com` | REST simples, refreshToken+deviceSN |

## Projetos

### nitaybz/geely-global-ha — a referência original

https://github.com/nitaybz/geely-global-ha (Python, HA integration, MIT)

- **Setup**: e-mail + country code → código de 6 dígitos por e-mail →
  cola o código → lista veículos → **provisiona cert mTLS por device**
  (persiste entre logins). Sem captcha no fluxo — o OTP REST não
  exige GeeTest.
- **Não usa TIM/push**: polling a cada 90s. Arquitetura muito mais
  simples e imune ao bug de socket morto que suspeitamos no app oficial.
- Capability-driven: `GET /geelyTCAccess/tcservices/capability/{VIN}
  ?pageSize=2000&pageIndex=1&vehicleType=0` → ~65 entradas com ranges,
  habilita só o que o trim tem.
- `SERVICE_CATALOG.md` documenta tudo wire-level (resumido abaixo).

### YossiKon/geely-connect — fork hardened

https://github.com/YossiKon/geely-connect (protocolo derivado do
nitaybz, MIT)

- **Testado em EX5 no Brasil** (+ EU, AU), EX2 (AU/EM, África do Sul,
  Colômbia), Starray PHEV. Capability-driven, ~88-101 entidades.
- Multi-região: legacy, SEA/APAC (`apis.ecloudkr.com`), EU (requer
  chaves locais), e regra de naming do app novo:
  `tsp-geely-api-<reg>.xcloudsvc.com` (cert) /
  `tsp-geely-apis-<reg>.xcloudsvc.com` (controle).
- EU exige arquivo local `geely_eu_app_keys.json` com **5 campos**
  extraídos do app: `hmac_access_key`, `hmac_secret`, `snc_secret`,
  `vin_key_hex`, `vin_iv_hex` — o repo não redistribui. (Campos equivalentes existem nas demais regiões do app intl.)
- Nota: `vin_key_hex`/`vin_iv_hex` implicam que **o app EU criptografa
  o VIN/posição nas requisições** — no nosso app intl vimos
  lat/lon em claro no PlatformVehicleStatus (região NA pode não
  encriptar, ou encripta em campo diferente).

### ranrinc/geely_connect_ex2 — fork EX2-específico

https://github.com/ranrinc/geely_connect_ex2

- Escopo `E22H`/`E22H-G` APAC (`apis.ecloudkr.com`), dashboard que
  **replica a UI do app oficial** — referência visual pro nosso
  Flutter app.

### suyunkai/geely-galaxy-assistant — app chinês, provavelmente irrelevante

https://github.com/suyunkai/geely-galaxy-assistant — JS + MQTT → HA,
para o app 吉利银河 (Galaxy E5 China). Backend REST simples
(`galaxy-user-api.geely.com`), auth por refreshToken+deviceSN.
Protocolo totalmente diferente do nosso — só registrar que existe.

## Catálogo de serviços (do SERVICE_CATALOG do nitaybz)

Duas famílias de endpoint, ambas mTLS com cert provisionado:

**1. `PUT /remote-control/vehicle/telematics/{VIN}`** — mesmo envelope
que capturamos (`command`, `creator:"tc"`, `serviceId`,
`serviceParameters[{key,value}]`, `operationScheduling`, `timestamp`,
`userId`).

**2. `POST /charge-server/ecarx_charge_set/{VIN}`** (+ `GET ?bizType=N`):
- `bizType=4` Parking Comfort schedule
- `bizType=6` **carga agendada** — cobre nosso tech debt!
  Write key é `chargeModel` (não `rbcModel` — bug clássico: mandar
  `rbcModel` faz o server rejeitar `rbcStartTime`). `command:start`
  = enable+arm, `stop` = disable; janela `rbcStartTime`/`rbcEndTime`
  sempre populada.
- `bizType=7` rapid warm/cool composto (AC + seats + vent janela;
  `pos` numérico estilo Zeekr: `11`=driver `19`=passenger).

**Status**: `GET /remote-control/vehicle/status/{VIN}` +
`GET /remote-control/vehicle/status/state/{VIN}` (flags `*Active`).

### ⚠️ Dialeto diferente de serviceIds

O app EU/global usa sufixo `_2` e param keys diferentes do nosso
intl NA — **o mesmo carro, dialetos distintos**. Nossos captures
valem pro backend `ecloudus.com`; os deles pro `ecloudeu.com`.

| Função | EU (community) | Nosso intl NA (capturado) |
|---|---|---|
| Lock/Unlock | `RDL_2`/`RDU_2` `[{door:all}]` | `RDU` |
| Unlock trunk | `RDU_2` `[{target:trunk}]` | `RTU` |
| Frunk | — | `RLU` |
| Find car | `RHL` `[{rhl:horn-light-flash}]` | `RHL` |
| Clima | `RCE_2` `[{rce.conditioner:"1"},{rce.temp:"22.0"}]` | `RCE` `[{rce:"22"}]` |
| Desembaçador | `RCE_2` `[{rce.conditioner:"2"},{rce.level:"2"}]` | — |
| Seats heat/vent | `RCE_2` `[{rce.level},{rce.heat|ventilation:<seat>}]` | — |
| G-Clean | `RCC_2` `[{rcc.ventilation:"cabin"}]` | — |
| Janelas | `RWS_2` `[{target:window|sunshade|sunroof|ventilate}]` | `RWS` `[{rws:window|ventilate|all}]` |
| Carga stop/restart | `RCS` `[{operation},{rcs.terminate|restart}]` | — |
| Temp AC | string 1 decimal `"22.0"` | inteiro `"22"` |

Hipótese: o backend aceita ambos os dialetos por região, ou o
`platformVersion=V10` do nosso carro usa o dialect antigo. Vale testar
`RCE_2` contra `apis.ecloudus.com` quando tivermos client próprio.

## Outros aprendizados do catálogo

- **AC setpoint não é legível do servidor** — o cloud não guarda;
  apps cacheiam localmente e re-puxam a cada set. Nosso Flutter app
  idem (persistir o último setpoint).
- `airBlowerActive` só liga pra G-Clean no EX5 (não pra AC/defrost).
- Seat positions: strings `front-left`… no telematics vs `pos:"11"/"19"`
  no charge-server — dois vocabulários no mesmo backend.
- Steering wheel heat: campo existe, comando não confirmado —
  candidatos `rce.steel_wheel_heating`/`rce.swh`/`bw` no bizType=7.
- G-Clean mutualmente exclusivo com AC/defrost.

## Implicações pro nosso app Flutter

1. **O caminho inteiro já é provado em Python**: OTP login (sem
   captcha!), cert provisioning, mTLS, comandos, status. Port para
   Dart é direto (`HttpClient` + `SecurityContext`).
2. **Polling > TIM push** — começar com polling (~90s) evita o canal
   mais frágil do app oficial.
3. Credenciais por região: cada instalação usa as suas próprias
   (env `GEELY_APP_ID_*`/`GEELY_APP_SECRET_*`, ver
   `jelly-app/functions/.env.example`); os hosts por região estão em
   `jelly-app/functions/geely_client/const.py`.
4. Carga agendada (`bizType=6`), seats, defrost, G-Clean, parking
   comfort — funcionalidades que não exercitamos no app oficial já
   estão documentadas no catálogo deles.
5. Risco: não-oficial; a Geely pode mudar a API a qualquer momento
   (o histórico de issues do geely-connect mostra que isso acontece).
