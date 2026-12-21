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

## Notas

- IDs do fornecedor seguem `0x21xxxxxx` (custom) e os AOSP `0x11xxxxxx`;
  o bitmask alto indica grupo/área.
- Algumas props leêm `null`/valor fixo — o dump da sua unidade mostra o
  estado real; calibrar pelos comentários no `CarProps.java`.
- Writes existem (raro) — ex.: `SETTING_FUNC_PDC_SWITCH` liga/desliga o
  sensor de ré. Ver `pdc-volume.md` para os mapeamentos.
