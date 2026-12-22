# VHAL — propriedades do carro (Vehicle HAL)

A central expõe o VHAL do Android Automotive via `CarPropertyManager`
— ~1700 propriedades nomeadas (marcha, velocidade, ignição, HVAC,
portas, radar, DVR, AVM, bateria…). Este doc ensina a gerar o mapa na
sua própria unidade e resume o que os apps usam.

## Gerando o mapa na sua unidade

```bash
adb connect <car-ip>:5555
adb -s <car-ip>:5555 shell dumpsys car_service > vhal_properties.txt
```

Cada bloco do dump traz `Property:<id>`, tipo, acesso (R/W/RW), config
(min/max, enum) e último valor — suficiente para chamar
`getProperty(id)`/`subscribePropertyEvents`/`setProperty` por reflexão
(ver `como-fazer-seu-app.md`).

## Propriedades usadas pelos apps

Os IDs efetivamente usados ficam como constantes documentadas no
código — a fonte de verdade é o comentário ao lado de cada `0x…`:

| app | arquivo | props |
|---|---|---|
| `dashcam` | `src/main/java/dev/jelly/dashcam/CarProps.java` | marcha, ignição, setas, farol, freio/EPB/auto-hold, crash/ADAS/DVR emergency, hood/portas, GPS/velocidade |
| `settings` | `src/main/java/dev/jelly/settings/CarProps.java` | PDC/PCP volume do bip do sensor de ré + alavancas adaptapi (ver `pdc-volume.md`) |

Exemplo do padrão de acesso (`dashcam/CarProps.java`):

```java
CarPropertyManager pm = ...;          // via reflexão em Car#create
int v = (int) pm.getProperty(Integer.class, 0x2140800f /*GEAR_SELECTION*/, 0)
        .getValue();
pm.registerCallback(listener, 0x11400408 /*TURN_SIGNAL_STATE*/, 0.0f);
```

## Cruzamento com projetos da comunidade

Fontes externas que documentam IDs desta unidade — úteis como referência,
mas **leia com senso crítico**: aqui separamos o que nós mesmos já
validamos no carro do que só está documentado fora.

### Ex2-Energia (Saullo) — github.com/saullomiguel-lab/Ex2-Energia

App da comunidade (painel de energia/cargas). Os IDs vêm do projeto do
Timóteo (`Timoteohss/geelybattery_releases`, Apache-2.0) + leituras
próprias. O repo dele documenta ~80 props com fórmulas de decode
(`VehicleProps.kt` + tabela no README).

**Marcha — mesma técnica, detalhes diferentes:**

| | dashcam (`CarProps`) | Energia (`CarReader.readGear`) |
|---|---|---|
| primária | `CURRENT_GEAR` `0x11400401` ✓ viva | `CURRENT_GEAR` `0x11400401` |
| fallback | `GEAR_SELECTION` `0x2140800f` (vendor) | `GEAR_SELECTION` `0x11400400` (AOSP) |
| área | só `0` | tenta `-1`, depois `0` |
| decode | switch exato (1→N,2→R,4→P,8→D) | bitmask D>P>R>N |

Status de cada finding:

- **`0x11400400` (GEAR_SELECTION AOSP) — provável, NÃO confirmado por nós.**
  No app dele, `CURRENT_GEAR` é testado antes e sabemos que ela responde
  — então a UI mostrando marcha não prova que `0x11400400` esteja viva;
  a nota de decode no README dele é idêntica à spec AOSP (`VehicleGear`),
  pode ser transcrição da documentação. Validar com
  `getProperty(0x11400400, 0)` na unidade antes de usar como fallback.
- **Área `-1`** — heurística dele, não sabemos se retorna algo nesta
  stack (`-1` não é área válida no padrão). Candidata a probe extra para
  props que lemos `null` na área `0`.
- **Decode por bitmask** — mais tolerante a valores transitórios que o
  nosso switch exato (que devolve "—" em valores compostos).

**Props que ele documenta e nós não temos mapeadas** (plausíveis,
pendentes de validação no carro — ver `VehicleProps.kt` dele p/ fórmulas):
`IPKFUEL_VEHICLE_SPEED` `0x2140A258` (km/h exato do painel, `raw*0.05625`),
`AC_AMBIENT_TEMP` `0x2140A377` (`(x−80)/2` °C), `BODY_BATTERY_U_BATT_INFO`
`0x21408006` (12V, décimos de V), posições de portas/frunk/porta-malas/
vidros (`DOOR_POS_VENDOR`, `WINDOW_POS_READ`…), regen `0x2140A6F3`, modo
de condução `0x214020D5` e a família de recarga/V2L
(`CHARGING_*`, `DISCHARGING_*`, `DCHA_*`).

**`roadcastd`** — o APK dele embute um daemon nativo (do projeto do
Timóteo) que lê o VHAL **direto pelo `vehicle@2.0-service`**, sem o Car
service, e expõe sinais CAN por socket `@roadcast`. Os strings mostram
sinais vendor de marcha que valem investigar: `VCU_ModeGearDisplaySts`,
`BCM_ReverseGearInfo`, `VCU_GearRemind`. Caminho alternativo se um dia o
Car service limitar leituras.

## Notas

- IDs do fornecedor seguem `0x21xxxxxx` (custom) e os AOSP `0x11xxxxxx`;
  o bitmask alto indica grupo/área.
- Algumas props leêm `null`/valor fixo — o dump da sua unidade mostra o
  estado real; calibrar pelos comentários no `CarProps.java`.
- Writes existem (raro) — ex.: `SETTING_FUNC_PDC_SWITCH` liga/desliga o
  sensor de ré. Ver `pdc-volume.md` para os mapeamentos.
