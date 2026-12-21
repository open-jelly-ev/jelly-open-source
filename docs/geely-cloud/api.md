# Geely intl app — mapa de API (v2.0.5)

Mapa das chamadas do app oficial (tráfego + telemetria que o próprio
app narra): hosts, identidades, login, comandos TSP.


## Hosts

| Host | Papel |
|---|---|
| `access-app-global.geely.com` | auth global: captcha v3, login OTP (`/cidpsso/user/v3/login`), legacy-renegotiation TLS |
| `m-lcmsam-us.geely.com` | REST da região NA (`/cidpcar/`, `/cidpsso/`, `/api/*`) |
| `m-lcmsam-eu.geely.com` | masterInfo EU (config referencia) |
| `m-us.geely.com` / `m-eu.geely.com` | h5 hosts |
| `api.ecloudus.com` | provisioning do cert mTLS (HTTP comum) |
| `apis.ecloudus.com` | **TSP API** — mTLS + CA privada (comandos do carro) |
| `applog-api.ecloudus.com` | telemetria ECARX terminal-service |
| `captcha4.geely.com` | GeeTest gt4 (slider puzzle, `captchaId=&lt;id&gt;`) |
| `us1-openway.guance.com` | telemetria de app (DataFlux) — vaza bodies completos |
| `*.my-imcloud.com` / `*.im.qcloud.com` :9971 | Tencent IM (push) — TCP crua |

## Identidades

Cada conta/veículo tem um conjunto de ids encadeados (valores mascarados —
os seus aparecem nas respostas do login):

- `userId`/`oneId` = `15XXXXXXXXXX`; `imAccid` = `os_api_<userId>`
- `tspUserId` = identidade do veículo, cert próprio
- VIN do veículo — campo `vin` nas respostas; a região do backend vem de
  `tspInfo[].serviceRegion` (fallback `edgeInfo.code`)
- TSP info: `serviceRegion=<região>, tspCode=TSP_<região>`; edge
  `m-lcmsam-<região>`
- userToken da sessão (header `token` das chamadas cidpsso)
- SDK config: `appid`/`operator`/`signSecret` provisionados pelo app,
  `isHttpsMutualAuth=true`

## Fluxo de login (HTTP)

```
POST access-app-global.geely.com/cidpsso/captcha/v3/...   (GeeTest verify)
POST access-app-global.geely.com/cidpsso/user/v3/log...   (OTP login)
GET  m-lcmsam-us.geely.com/cidpcar/vehicleOwner/v1/listControlCars
POST m-lcmsam-us.geely.com/cidpsso/vehicleOwner/v1/setDefaultCar  → {"code":10000000}
GET  m-lcmsam-us.geely.com/cidpsso/user/v3/info           → UserInfo(token=…)
POST m-lcmsam-us.geely.com/cidpsso/oauth2/v1/getCode      → authCode p/ TSP
GET  m-lcmsam-us.geely.com/cidpsso/area/v1/getPhoneA…     (56.8k — tabela de áreas)
POST api.ecloudus.com/auth/cert/info                      → cert metadata
POST api.ecloudus.com/auth/cert/file                      → cert mTLS (~1.4k)
```

SetDefaultCar no backend retorna `{"code":10000000,"data":{"result":true}}`
— sucesso de seleção depende do TSP login seguinte.

Outros endpoints REST vistos: `api/app/parameter/toc/cli…`,
`api/cms/banner/get`, `api/announcement/query`,
`api/user/client/package/v…`, `api/flowConfig/queryFlowC…`,
`api/misc/getCurrentTime`, `api/agreement/signedAgree…`.

## Protocolo TSP (comandos do carro)

`POST apis.ecloudus.com/...` — **mTLS** (cert provisionado +
`operator=geely`, `appid`, `signSecret`, authCode do getCode).
Resultado vem por **push TIM** com o mesmo `sessionId`.

Request (narrada pelo app, tag `CarControlCmd`):

```json
{"command":"start|stop","creator":"tc","engStrtType":null,
 "latest":null,"operation":null,
 "operationScheduling":{"duration":60,"interval":0,"occurs":1,
   "recurrentOperation":false,"scheduledTime":null},
 "pin":null,"serviceId":"<SID>","serviceIdStr":null,
 "serviceParameters":[{"key":"<sid_lower>","value":"<v>"}],
 "sessionId":null,"timestamp":"<ms_epoch>","userId":null,"traceId":null}
```

Push de resultado: `Ge_PushBody(vin=…, serviceId=<SID>,
serviceResult=Ge_PushServiceResult(operationResult=<n>),
sessionId=<cmd sessionId>, description=…, descriptionCode=<SID>_<n>)`

### serviceId → função (confirmado)

> **Nota 2026-12-11 (jelly-app, teste físico no carro):** os serviceIds 1.0
> `RDL`/`RDU` são aceitos pelo gateway (`op=1`) mas **não executam** — o
> dialeto `_2` funciona: `RDL_2`/`start`/`[{door:all}]` trava e
> `RDU_2`/`start`/`[{door:all}]` destrava (confirmado fisicamente 2×).
> `RTU`/`start`/`[]` abre o porta-malas e `RLU`/`start`/`[{operation:1},
> {rlu.target:1}]` abre o frunk (1.0, físico). Comandos executam em ~5-10s;
> `duration:0` vira "zumbi" na fila e o TSP só permite um pendente
> ("last request has not yet been executed"). Remote start (`RCE`) trava
> as portas automaticamente. Resultado real só vem via push TIM.

| serviceId | TSP name | Função | params / resultado |
|---|---|---|---|
| RDU | 解闭锁指令 | travar/destravar portas | ✅ op=0, ~5.1s |
| RHL | 寻车指令 | localizar (farol+buzina) | ❌ op=2 com porta aberta |
| RTU | 后备箱指令 | porta-malas | ✅ op=0, ~7.2s |
| RLU | 前仓盖指令 | frunk (capô frontal) | ✅ op=0, ~6.7s |
| RCE | 空调指令 | climatização | ver abaixo |
| RWS | 车窗指令 / 透气指令 | janelas / ventilação | ver abaixo |
| RVS | — | status do veículo (push espontâneo "Vehicle status data has been updated") | op=15 |
| RCDS | — | carga (push "Carga concluída", `CHARGE_COMPLETE_WARN_1`) | op=0 |
| PARK | — | alerta de estacionamento ("Janela do motorista não fechada") | op=60 |

### RCE — clima

```
ligar:      {"command":"start","serviceParameters":[{"key":"rce","value":"22"}]}
mudar temp: {"command":"start", ... "value":"26"}     (novo start)
desligar:   {"command":"stop", ... "value":"17"}      (última temp)
```

`rce` = temperatura em °C (`ClimateCapability minTemperature=15.5,
maxTemperature=28.5`). `duration=30` (min) no EnvClimateParam.

### RWS — janelas

```
ventilar: {"command":"start","serviceParameters":[{"key":"rws","value":"ventilate"}]}
abrir:    {"command":"start","serviceParameters":[{"key":"rws","value":"window"}]}
fechar:   {"command":"stop", "serviceParameters":[{"key":"rws","value":"all"}]}
```

### Queries (车控查询)

| name | retorna |
|---|---|
| getVehicleStatus | `PlatformVehicleStatus` completo (~600ms) |
| 车辆开关状态 | `PlatformVehicleSwitch` (switches) + status |
| 查询预约充电 | `ReservationChargeInfo` (scheduleTime start/end) |
| getVehicleCapability | `PlatformCapacity.baseList` (functionId por feature) |
| vehicleUpdate | set-default / refresh pós-ação |

Capability items têm `functionCategory=remote_control` e
`functionId` tipo `remote_window_open` — enumera o que a
plataforma suporta por modelo.

## Schema de status (PlatformVehicleStatus)

```
vin, carFromSource=tsp, updateTime
basicVehicleStatus:
  distanceToEmpty=200, distanceToEmptyOnBatteryOnly,
  doorLockStatus, lightHornStatus, odometer, preClimateActive,
  position=VehiclePosition(latitude=<lat>, longitude=<lng>)
vehicleBatteryStatus:
  chargeLevel=80, chargeSts=0, isCharging=false, isPluggedIn=false,
  voltage=12.6, chargerState, timeToFullyCharged, bmshChgConnState
vehicleClimateStatus:
  drvHeatLv/drvVentSts/passHeatLv…/preClimateActive/isAirCleanOpen
electricVehicleStatus (Segment2, raw json):
  acChargePower, averPowerConsumption, disChargePower…
vehicleSwitchStatus = PlatformVehicleSwitch:
  campingModeActive, copActive, driftModeActive, engineState,
  powerMode, rvsEnable, ldacStatus, parkingComfortStatus…
```

### Portas (verificado abrindo cada uma fisicamente)

```
doorOpenStatus{Driver,Passenger,DriverRear,PassengerRear}: 0=fechada 1=aberta
doorLockStatus{Driver,Passenger,DriverRear,PassengerRear}: 1=destravada 2=travada
```

## operationResult (push serviceResult)

| valor | sentido |
|---|---|
| 0 | sucesso |
| 2 | falha de execução (state-gated: porta aberta, estado inválido…) |
| 15 | RVS status update |
| 60 | PARK alerta |
| code=1008 | `认证失败` — falha de auth TSP (cert/re-sign/login) |
| code=10000000 | sucesso (REST/legacy) |

## Latências observadas

Comando→push: ~5–10s típico (RDU 5.1s, RTU 7.2s, RLU 6.7s, RWS 6–10s,
RCE 4.3–6.4s). Queries ~0.5–1.4s. Falhas op=2 levam 4–8s.

## Não mapeado (tech debt)

- "Programar uma viagem" — agendamento de pré-clima/viagem
  (`operationScheduling.scheduledTime`/`recurrentOperation` estão no schema)
- Carga agendada set/cancel (`Carregamento programado` toggle, `Tempo de carga 23:00-07:00`)
  — **a comunidade já mapeou**: `POST /charge-server/ecarx_charge_set/{VIN}`
  `bizType=6` (ver `comunidade.md`)
- BLE digital key (GATT perto do carro — HCI snoop pendente)
- QR/pin (campo `pin` no payload — provável para comandos sensíveis)
