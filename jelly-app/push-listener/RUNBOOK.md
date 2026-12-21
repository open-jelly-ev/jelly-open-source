# jelly-push-listener — RUNBOOK

Ponte entre o push TIM (Tencent IM) da Geely e o jelly-app.

```
app oficial / TSP Geely ──C2C TIM──▶ listener (esta VM)
                                       │ login como os_api_<userId>
                                       │ (imToken vem de user/v3/info)
                                       ▼
                          Firestore geelyEvents + FCM → celular
```

Pra cada conta em `geelyAccounts/{id}` o serviço:

1. lê `secrets/credentials` (`userToken`/`userId`/`region`)
2. `GET m-lcmsam-<region>.geely.com/cidpsso/user/v3/info` → `imAccid` + `imToken`
   (o `imToken` **é** o userSig do TIM — não há geração de assinatura)
3. loga no TIM (SDKAppID `<sdkappid>`, `wss://<sdkappid>w4u.my-imcloud.com`)
4. lê o histórico das conversas C2C com o TSP
   (`os_api_112310260000006` = comandos/status, `os_api_112212100000001` = alertas)
5. decodifica `payload.extension` → `carMessageMap` → grava `geelyEvents` +
   dispara FCM multicast para `geelyAccounts/{id}/fcmTokens`

## Por que sessão efêmera (login → pull → logout por ciclo)

O SDK web do TIM depende de um long-poll auxiliar (`SyncUnreadMsgModule`) que
só funciona em browser. Em Node a sessão degrada ~15s após o `SDK_READY` e os
requests de roaming começam a dar `Request timeout` (code 2801). Em vez de
lutar com isso, cada ciclo de `POLL_MSG_SEC` abre login → puxa histórico →
logout (~1s de sessão viva). O `imToken` é cacheado e só refaz o
`user/v3/info` quando o login falha por userSig expirado.

Detalhe de Node ≥ 21: `WebSocket`/`navigator` já existem nativos — com a WS
nativa o login funciona mas o roaming timeouta. Os shims em `src/index.js`
forçam o pacote `ws` via `Object.defineProperty`.

## Deploy na VM (Oracle / qualquer host com Docker)

```bash
# 1. copiar o diretório inteiro (ou só Dockerfile+src+package*.json)
scp -r push-listener/ user@vm:~/jelly-push-listener

# 2. copiar o .env real (gerado na seção abaixo — NÃO commitado)
scp push-listener/.env user@vm:~/jelly-push-listener/.env

# 3. na VM
cd ~/jelly-push-listener
docker build -t jelly-push-listener .
docker run -d --name jelly-push-listener --restart unless-stopped \
  --env-file .env jelly-push-listener

# 4. operar
docker logs -f jelly-push-listener          # seguir logs
docker restart jelly-push-listener          # após editar .env
docker stop jelly-push-listener
```

Primeiro boot recomendado: `DRY_RUN=true` no `.env` → valida Firestore +
login TIM + parse sem gravar nem notificar. Depois `DRY_RUN=false` +
restart.

## Gerar o `.env` (primeira vez ou regerar)

O `.env` contém apenas duas coisas sensíveis: a service account do Firebase
(em base64) e os defaults do serviço. As credenciais Geely/TIM **não** vivem
no `.env` — são lidas do Firestore em runtime.

```bash
# 1. key da service account (appspot = a que as functions usam; se preferir
#    isolar, crie uma SA nova com papel "Editor de dados do Cloud Datastore"
#    + "Administrador do Firebase Cloud Messaging")
gcloud iam service-accounts keys create /tmp/jelly-listener-key.json \
  --iam-account your-firebase-project@appspot.gserviceaccount.com \
  --project your-firebase-project

# 2. montar o .env
cd jelly-app/push-listener
cp .env.example .env
B64=$(base64 -i /tmp/jelly-listener-key.json | tr -d '\n')
# macOS sed:
sed -i '' "s/^GOOGLE_CREDENTIALS_B64=.*/GOOGLE_CREDENTIALS_B64=${B64}/" .env
chmod 600 .env

# 3. revogar a key local se ela só servia pra gerar o .env (a mesma key está
#    dentro do .env — revogar só faz sentido se for regerar com outra SA)
# gcloud iam service-accounts keys delete <KEY_ID> \
#   --iam-account your-firebase-project@appspot.gserviceaccount.com
```

Rotação: regere a key, atualize `GOOGLE_CREDENTIALS_B64` no `.env`,
`docker restart`, e **delete a key antiga** no console IAM.

## Diagnóstico rápido

- `pull_msgs.js` — script one-shot que loga no TIM e despeja o histórico
  bruto das duas conversas do TSP (útil pra ver formato real de push novo):
  `GOOGLE_CREDENTIALS_B64=<b64> node pull_msgs.js`
- Push não chega: o TSP só empurra quando algo acontece — dispare um
  comando (ex.: localizar no app) ou aguarde um alerta/status do carro.
- `KICKED_OUT (userSigExpired)`: normal — o serviço refaz `user/v3/info`
  sozinho. Se persistir, o `userToken` no Firestore expirou → relogar a
  conta no app (o `geely_login` regrava as secrets).
- Realtime `MESSAGE_RECEIVED` não é confiável em Node — por isso o serviço
  poll o histórico; latência do evento ≈ `POLL_MSG_SEC`.

## Formato do evento (referência)

`TIMCustomElem.payload.extension` (string JSON) → `carMessageMap`
(string JSON interna):

```json
{
  "brand": "geely",
  "code": "RDL",                    // serviceId do comando/alerta
  "description": "[My Geely]...",   // texto localizado (idioma da conta)
  "descriptionCode": "2018",        // código → motivo da falha
  "feature": { "sessionId": "..." },
  "messageTime": 1797373257391,
  "noticeType": "...",
  "operationResult": 2,             // 0=executado, 1=aceito, 2=state-gate, 15=status
  "title": "...",
  "titleCode": "...",
  "vin": "LB3EXXXXXXXXXXXXXX"
}
```
