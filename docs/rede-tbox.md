# Rede do TBox (`tbox0`) — caminho 4G da IHU629G

Descoberto em 2026-12-08 testando direto no carro (ADB root).

## Topologia

```
TBox (ECU separada, com.jsbd.tbox / com.bicv.tboxupdate)
   │  modem 4G + SIM próprio — telemetria Geely, destrave remoto, OTA
   │  link interno apresentado como Ethernet
   ▼
IHU629G: interface tbox0  (192.168.225.99/24, gw+DNS 192.168.225.1)
```

- O modem **não pertence à central**: o RIL/CCCi do MTK está desligado
  (`init.svc.ccci*_mdinit: stopped`, `persist.radio.lte.chip: 0`,
  `persist.radio.mobile.data: [0,0]`). O 4G é do TBox; a central é só um
  cliente Ethernet dele.
- `dumpsys connectivity`: `tbox0` é uma Network `ETHERNET` normal,
  `Capabilities: INTERNET & VALIDATED` (everValidated=true — o próprio
  captive-portal check HTTP do Android passou por essa rede).
- Convive com WiFi simultaneamente: WiFi ganha o default por score
  (60 vs 50). **Sem WiFi, `tbox0` assume o default automaticamente** —
  provado com `svc wifi disable` (10 s): "Active default network" passa
  a ser a rede Ethernet do TBox e `ping 8.8.8.8` pela rota default
  funciona (~18 ms). Ou seja: apps normais recebem 4G do carro sempre
  que a WiFi está ausente — sem configuração extra.

## Alcance real (testado)

| Teste | Resultado |
|---|---|
| ping gateway `192.168.225.1` | OK 0.7 ms |
| ping `8.8.8.8` (rota explícita via tbox0) | **OK ~22 ms** |
| ping `1.1.1.1` | **OK ~27 ms** |
| ping `172.217.28.4` (Google) | **OK ~49 ms** |
| TCP `8.8.8.8:53`, `8.8.8.8:443`, `1.1.1.1:443` | **OPEN** |
| DNS via TBox (`ping www.google.com` sem WiFi, default=tbox0) | **RESOLVE** — o resolver do TBox (192.168.225.1) responde UDP/53 normalmente |
| portas no TBox (`22/23/53tcp/80/443/8080` em 192.168.225.1) | closed (não expõe serviços) |

Conclusão: **o TBox faz NAT e entrega internet completa para a central —
IP e DNS — pelo menos parado na garagem naquele dia.** Minha conclusão
anterior ("não roteia") estava errada — o `ping -I tbox0` falhava por
artefato de SO_BINDTODEVICE contra as regras de fwmark do netd, não por
firewall. Com rota explícita (`ip route add <ip> via 192.168.225.1 dev
tbox0`) o tráfego flui normal. **ATENÇÃO: esse foi o ÚNICO episódio de
WAN observado — a medição de 2026-12-09 em movimento e os 15 dias de
telemetria seguintes (14.290 probes, zero sucessos) mostram que o APN é
restrito na prática — ver "Medição em rolê real" e "15 dias de
telemetria" abaixo.**

## O problema real: `tbox0` é intermitente

Duas rodadas do mesmo teste (`svc wifi disable` por ~40s) deram
resultados opostos:

- **Central acordada**: `tbox0` assume o default, ping IP + DNS funcionam.
- **Central dormindo** (head unit ligada há ~21h, tela off): `Active
  default network: none`, `tbox0` não assume, DNS `unknown host`, até
  `ping 8.8.8.8` = `Network is unreachable`. **Sem WiFi a unidade fica
  100% offline.**

Além disso, o netd recria a Network Ethernet com frequência — os IDs
observados em <1 dia: 125 → 137 → 140 → 141. Cada recriação é um corte
breve de conectividade.

**Explicação mais provável do "Waze não funciona na rua"**: não é falta
de 4G nem DNS quebrado — é estado de sono. Com a ignição em ACC por
muito tempo, ou em transições, o TBox (ou a política de suspensão da
central) derruba o link. Em movimento, com a unidade bem acordada, o
caminho funciona — mas os flaps ocasionais se somam à variação de sinal
LTE. Um app sensível a corte (Waze) sente isso como "sem internet".

## Por que o Maps/Waze "não funciona" então

**Desconectar ≡ desligar para o roteamento**: o que decide a rota default
é a existência de uma Network WiFi ativa. WiFi ligada mas sem rede
associada não compete — `tbox0` vira default do mesmo jeito. Ou seja,
"esquecer a rede" e "desligar o módulo" são equivalentes (módulo ligado
só pode reassociar sozinho a redes salvas).

Observação do usuário na rua: **WiFi ligada e desconectada → Waze falha**
(mas o mesmo carro parado na garagem tem `tbox0` funcional). Isso descarta
a hipótese de rota disputada — a falha está no caminho do TBox em
movimento. Suspeitas a discriminar com dados de rolê real:

1. `tbox0` some/flapeia em movimento (já visto recriado 125→145 em <1 dia)
2. link UP mas WAN morta (LTE desregistrado, APN restrito a Geely)
3. link+IP ok mas DNS do TBox (192.168.225.1) sem resposta
4. rede ok e apps falham por outra razão

## Medição em rolê real (2026-12-09, Jelly NetProbe 0.2.0) — VEREDITO

~150 min de rua (WiFi sem rede associada → `tbox0` default), 349 amostras
com probes WAN bindados por Network:

| Probe | Resultado | Leitura |
|---|---|---|
| `tbox0` como default | 1749/1804 ticks (97%) | roteamento correto |
| `def_val` (VALIDATED) | **1 em 100%** | falso positivo! |
| `dns_tbox` / `dns_def` | ~98% ok (0-6ms) | resolver 192.168.225.1 vivo |
| `gw_ms` (ping 192.168.225.1) | OK | link local perfeito |
| **`tcp_tbox` (connect 1.1.1.1:443)** | **-1 em 349/349** | WAN morta |
| **`http_tbox` (generate_204)** | **-1 em 349/349** | WAN morta |
| `icmp8_ms` | -2 (EPERM) | uid 1000 não sai sem fwmark — não é prova |

**Resposta à hipótese: a #2 — link UP mas WAN morta.** O SIM do TBox está
num APN restrito que só alcança o backend da Geely (telemática, destrave
remoto). O VALIDATED do Android é falso positivo — o captive check deve
bater num endpoint que o APN privado alcança. DNS "funciona" porque é o
resolver do próprio TBox (link local), não prova de WAN.

Isso explica o Waze **nunca** ter funcionado no 4G (relato do usuário:
meses sem funcionar): DNS resolve, mas nenhum TCP sai — os apps veem
"sem internet". **Nenhum app na central resolve**: é restrição da
operadora/SIM. Opções reais de internet móvel: hotspot WiFi do celular
(central associa como cliente — já funciona) ou troca de SIM/linha do
TBox.

Pendente honesto: na garagem parado já medimos ping 8.8.8.8 ~20ms e TCP
443 aberto por essa mesma rede — ou seja, a WAN já funcionou em algum
estado. Ou a sessão de dados morre com o tempo/em movimento (flaps de
PDP), ou a política do APN varia. **Respondido pelos 15 dias de
telemetria abaixo: janelas de WAN são raríssimas — não dá pra contar.**

## 15 dias de telemetria (2026-12-08 → 12-22, NetProbe contínuo)

~129h de ticks (5s), 8.273 callbacks de rede, 16 boots — em casa, na rua
e em rolês reais. Total de **14.290 probes WAN** disparados sempre que o
default não era WiFi:

| Probe | Positivos | Leitura |
|---|---|---|
| `tcp_def` + `tcp_tbox` (connect 1.1.1.1:443, bindado por Network) | **0 / 14.290** | WAN morta sempre |
| `http_def` + `http_tbox` (generate_204) | **0 / 14.290** | idem |
| `icmp8` (ping 8.8.8.8) | 4 / 17.331 | vazamentos pontuais ~24-59ms |
| `gw` (ping 192.168.225.1) | 12.993 / 12.999 | link IHU↔TBox perfeito |
| `dns_tbox` (resolve `www.google.com` via 192.168.225.1) | 59.408 / 60.901 (~97%) | resolver do TBox vivo |

**Veredito**: o APN do SIM Geely confirma-se restrito em uso real —
TCP:443 e HTTP nunca abriram fora do episódio isolado na garagem
(2026-12-08, sessão PDP recém-estabelecida?). Tratar o 4G do carro como
**inexistente para apps**: a única WAN da IHU é WiFi (hotspot/casa).
O que o TBox faz pela IHU é só gateway local + DNS forwarding — e é por
ele que a telemática Geely roda (canal próprio, fora do Android).

Redes WiFi observadas no período: rede doméstica, hotspot do celular e
redes de terceiros, além de ~17k ticks sem WiFi (rua/offline).

### Consequência prática

- **Internet móvel da IHU = hotspot do celular.** Associa como cliente
  normal e é o único caminho WAN que existe na prática.
- Sem celular, a IHU fica 100% offline — mas os comandos remotos Geely
  continuam funcionando porque rodam no modem/stack do próprio TBox
  (canal TSP dedicado), não pelo Android.
- O `def_val=VALIDATED` durante esses períodos é falso positivo
  confirmado em escala: o captive check passa mas nenhum TCP sai
  (o endpoint do check provavelmente é alcançável pelo APN privado).
- Única superfície aberta: **UDP/53 upstream funciona** — DNS real
  resolve via tbox0 com WAN morta. Suficiente pra DNS tunneling de
  telemetria mínima em teoria (~KB/s, iodine-style), mas frágil e
  claramente fora do design pretendido pela Geely.

## Scan de whitelist por host (2026-12-28, NetProbe 0.3.0)

O `VALIDATED` falso-positivo levantava a pergunta: se o captive check do
Android passa pelo APN, haveria uma **whitelist de hosts** na
operadora — e talvez ela incluísse endpoints Google/Firebase. Experimento:
a cada 10 min o NetProbe sonda 15 hosts bindados na `tbox0` com 4 probes
cada — `dns` (resolve pelo 192.168.225.1), `tcp` (connect :443),
`https` (GET com TLS+SNI — pega filtro por hostname) e `http` (GET :80).

Lista: `connectivitycheck.gstatic.com`, `clients3.google.com`,
`www.google.com`, `www.gstatic.com`, `www.googleapis.com`,
`android.googleapis.com`, `firestore.googleapis.com`, `fcm.googleapis.com`,
`mtalk.google.com`, `storage.googleapis.com`, os backends Geely
`access-app-global.geely.com`, `m-lcmsam-us.geely.com`, `api.ecloudus.com`,
`captcha4.geely.com` e o host do próprio RTDB (`*.firebaseio.com`).

Resultado em 5 sweeps (~1h50 de cobertura, com a unidade acordada e um
rolê no meio):

| Host | dns | tcp | https | http |
|---|---|---|---|---|
| `api.ecloudus.com` | ~500-5600ms | -1 | **200 em 2 sweeps** | -1 |
| todos os outros 14 | resolve quando tbox0 up | -1 | -1 | -1 |

Leitura:

- **A whitelist existe e é por host**: `api.ecloudus.com` (backend da
  telemática Geely) completou TLS+GET inteiro em 2 sweeps enquanto TODOS
  os demais falhavam — incluindo o endpoint do captive check. O `tcp`
  cru -1 com `https` 200 sugere que o caminho aprovado não é connect
  genérico (SNI-aware ou stateful por sessão APN).
- **É intermitente**: o mesmo host passou 2× seguidas e falhou nos 3
  sweeps seguintes — provavelmente atrelado à sessão de dados que o
  TBox abre para a telemática, não a uma regra estática.
- **Nada explorável**: o único destino que passa é servidor da Geely —
  não dá pra hospedar telemetria própria ali. Google/Firebase/RTDB: zero
  passagem em todos os sweeps.
- **DNS continua sendo a única saída genérica**: com `tbox0` no ar,
  nomes arbitrários resolvem (recursão upstream real). Confirma o caminho
  do DNS tunnel como único transporte próprio possível — upload por
  subdomínios de um domínio próprio, download por respostas TXT.

Resultados também sobem para `cars/<id>/netprobeScan` no RTDB a cada
sweep quando há WAN real para o upload (WiFi/hotspot).

## Jelly NetProbe (`netprobe/`, `dev.jelly.netprobe`)

Sonda dedicada para capturar isso em campo. Foreground service +
BOOT_COMPLETED, loga em `/sdcard/Download/netprobe/netprobe_*.jsonl`:

- **Eventos** `ev:"cb"` dos callbacks `registerNetworkCallback` (wifi +
  ethernet) e `registerDefaultNetworkCallback` — captura flaps <5s que
  polling perderia
- **Tick a cada 5s** `ev:"tick"` com: `def` (tipo da rede default) +
  `def_val` (VALIDATED), `wifi_en`/`wifi_conn`/`wifi_val`/`ssid`,
  `eth_up`/`eth_val`/`eth_ip`, `dns_def_ms`/`dns_tbox_ms` (resolução
  bindada por Network — distingue "DNS morto" de "IP morto"),
  `icmp8_ms` (ping 8.8.8.8; -2=EPERM), e **probes WAN** quando o default
  não é WiFi: `tcp_def_ms`/`tcp_tbox_ms` (connect 1.1.1.1:443 bindado),
  `http_def`/`http_tbox` (generate_204 — o mesmo check do VALIDATED),
  `gw`/`gw_ms` (ping no gateway)
- Rotação diária, cap 50MB; validado em ciclo svc wifi off/on —
  capturou a transição `def:wifi→eth→wifi` e o DNS do TBox respondendo

## Como um app usa o 4G sem tocar no TBox

`ConnectivityManager.requestNetwork` com `TRANSPORT_ETHERNET` + bind
da conexão naquela Network — sem permissão especial, sem root:

```java
ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
cm.requestNetwork(
    new NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build(),
    new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network n) {
            // n.openConnection(url)  -> HTTP via 4G do TBox
            // ou n.bindSocket(sock)  -> socket dedicado
        }
    });
```

Uso ideal: **telemetria dedicada** — processo continua com default WiFi
(vídeos/downloads grandes no hotspot), e um socket/thread abre HTTP(S)
bindado no `tbox0` para GPS/eventos. Latência ~20-50 ms típica de LTE;
DNS da rede `tbox0` é o `192.168.225.1` (netd roteia as queries por rede
bindada automaticamente).

## Cautelas

- Metering: a Network `tbox0` não tem cap `NOT_METERED` — sistema a trata
  como limitada; ideal só para payload pequeno (JSON), nunca bulk upload.
- Ciclo de vida: a Network some/reaparece com sleep do TBox (observado:
  IDs recriados 125→137→140→141 em <1 dia; com a unidade dormindo a rede
  some por completo e até ping puro falha). Tratar `onLost`/
  `onCapabilitiesChanged` e re-registrar o request — e não assumir que
  "sem resposta" = sem rede.
- Não testado: throughput real (a WAN estava morta no único rolê medido).
- **Provado em campo: a WAN geral NÃO funciona em uso real** — TCP 443 e
  HTTP 204 = -1 em 100% de 14.290 probes ao longo de 15 dias
  (2026-12-08 → 12-22). O APN do SIM Geely é restrito; o ping/TCP que
  passou na garagem foi exceção isolada. Tratar como indisponível, não
  intermitente.
