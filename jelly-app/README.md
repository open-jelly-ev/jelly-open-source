# jelly-app — cliente My Geely não-oficial

Flutter app + backend Firebase que replica o My Geely (`com.geely.android.intl`)
sem as limitações dele: uma **sessão Geely server-side** (cert mTLS +
token cidpsso provisionados uma vez) compartilhada por vários usuários
Firebase, e **push FCM sintetizado de diffs de polling** — funciona com o
app fechado, ao contrário do app oficial que depende do socket TIM vivo.

```
Geely cloud                       Firebase your-firebase-project               phones
─────────────                    ───────────────────              ───────
access-app-global (OTP/login) ◄─  geely_verify_otp ──┐
/auth/cert/file (cert mTLS)   ◄─   provisioning     │   app A ─┐
apis.ecloudus.com (mTLS cmd)  ◄─   poll_vehicles    ├── FCM ──► app B ─┤ Firebase Auth
                                  a cada 5 min ──►  │          app C ─┘ (Google)
                                  vehicles/{vin} ◄──┴── Firestore stream
                                  diffs → geelyEvents → FCM multicast
```

Protocolo TSP documentado em `../docs/geely-cloud/api.md`; client
vendored de `../refs/geely-connect` (`functions/geely_client/`).

## Layout

- `app/` — Flutter Android (`dev.jelly.app`): Google sign-in → lista
  de veículos → FAB → fluxo OTP → tela do veículo.
- `functions/` — Cloud Functions Python 3.12 (codebase `jelly`):
  callables `geely_request_otp`, `geely_verify_otp`, `geely_command`,
  `geely_refresh`, `geely_share`, `geely_unshare` + scheduler
  `poll_vehicles` (*/5min).
- `functions/geely_client/` — port vendorizado do `geely-connect`:
  `api.py` (client TSP mTLS), `captcha.py` (provider — manual por
  padrão), `const.py`/`region_keys.py` (hosts por região; credenciais
  via env, não inclusas).
- `functions/store.py` — Firestore helpers: secrets, client factory.
- `firestore/` — rules + indexes (deploy via `firebase.json` raiz).

## Firestore schema

```
geelyAccounts/{accountId}
    ownerUid, ownerEmail, geelyEmail, country, memberUids[], status?
    secrets/credentials      userToken, userId, certPem, keyPem, deviceId,
                             region, clientId  (rules: if false — só Admin SDK)
    fcmTokens/{uid}          token, platform, email, updatedAt
vehicles/{vin}
    accountId, nickname, series, modelCode, region, memberUids[],
    status{} (flattened), rawStatus{}, lastPollAt
geelyEvents/{autoId}         type=command|vehicle_event|account_linked
otpChallenges/{id}           uid, email, attempts (server-only; TTL 15min, 5 tentativas)
rateLimits/{uid|uid:vin}     lastOtpAt / lastRefreshAt (60s/15s)
```

## Setup do zero

1. **Firestore DB** — criar no console, Native mode,
   `<region>` (criação exige Owner; provê App Engine).
2. **Rules + indexes**: `firebase deploy --only firestore` (Editor basta).
3. **Functions**:
   ```bash
   cd jelly-app/functions
   python3.12 -m venv venv && venv/bin/pip install -r requirements.txt
   cp .env.example .env   # credenciais do app Geely, ver abaixo
   # descoberta às vezes estoura o timeout de 10s do firebase-tools:
   FUNCTIONS_DISCOVERY_TIMEOUT=60 firebase deploy --only functions:jelly
   ```
   **Credenciais do app Geely não são incluídas** — cada instalação usa
   as suas próprias, obtidas por canal autorizado, em
   `GEELY_APP_ID_<REGIÃO>`/`GEELY_APP_SECRET_<REGIÃO>` (EU/NA/APAC) no
   `.env` (gitignored). Sem elas, `geely_verify_otp`/`geely_command`
   falham com erro claro por região.
   **Captcha do login**: o provider padrão é manual — `geely_request_otp`
   aceita o proof resolvido pelo usuário (`passToken`, `lotNumber`,
   `captchaOutput`, `genTime`) e falha com instrução se ausente. Uma
   instalação pode plugar um solver próprio com
   `GEELY_CAPTCHA_PROVIDER=solver` + um módulo `geetest_solver.py`
   local (path gitignored — não versionado aqui).
4. **IAM invoker** (Cloud Run exige; conta deployer precisa de
   `roles/run.admin` ou Owner):
   ```bash
   for f in geely-command geely-refresh geely-request-otp \
            geely-verify-otp geely-share geely-unshare; do
     gcloud run services add-iam-policy-binding $f \
       --region <region> --project your-firebase-project \
       --member allUsers --role roles/run.invoker
   done
   ```
   `poll_vehicles` não usa invoker público — o Cloud Scheduler a chama
   via OIDC com `YOUR_PROJECT_NUMBER-compute@developer.gserviceaccount.com`
   (esse SA precisa de `roles/run.invoker` no service `poll-vehicles`).
   Se o deploy não criar o job (falha de IAM aborta antes), criar à mão:
   ```bash
   gcloud scheduler jobs create http firebase-schedule-poll_vehicles-<region> \
     --project your-firebase-project --location <region> \
     --schedule "*/5 * * * *" --http-method POST \
     --uri "$(gcloud functions describe poll_vehicles --region <region> \
              --project your-firebase-project --gen2 --format='value(serviceConfig.uri)')" \
     --oidc-service-account-email YOUR_PROJECT_NUMBER-compute@developer.gserviceaccount.com
   ```
5. **App Firebase**: `firebase apps:create android jelly
   --package-name dev.jelly.app`; registrar SHA-1 do signing key
   (`firebase apps:android:sha:create <appId> <sha1>` — p/ Google
   sign-in); `firebase apps:sdkconfig ANDROID <appId> -o
   app/android/app/google-services.json`; atualizar
   `app/lib/firebase_options.dart` com o appId; copiar
   `app/lib/jelly_deploy.dart.example` → `jelly_deploy.dart` e setar
   `kJellyFunctionsRegion` = região do deploy (mesma de
   `JELLY_FUNCTIONS_REGION` no `.env` das functions).

## Build + publish do APK

```bash
# bump version: em app/pubspec.yaml (o +N vira o build do App Dist)
cd jelly-app/app
flutter analyze && flutter test
flutter build apk --release
firebase appdistribution:distribute \
  build/app/outputs/flutter-apk/app-release.apk \
  --app YOUR_ANDROID_APP_ID \
  --project your-firebase-project --groups testers --release-notes "..."
```

Release usa a debug key (mesma convenção do jelly_sentinel).

## Comandos TSP suportados (dialeto NA/intl)

`geely_command` aceita `{vin, serviceId, command, params, duration,
latest}` — whitelist em `main.py:ALLOWED_SERVICE_IDS`:

| Ação              | serviceId | command | params                          |
|-------------------|-----------|---------|----------------------------------|
| travar            | RDL       | start   | —                                |
| destravar         | RDU       | start   | —                                |
| localizar         | RHL       | start   | rhl=horn-light-flash, dur 6      |
| porta-malas       | RTU       | start   | —                                |
| frunk             | RLU       | start   | — (latest=true)                  |
| AC ligar/setpoint | RCE       | start   | rce="22", dur 60                 |
| AC desligar       | RCE       | stop    | rce=<última temp>                |
| janelas ventilar  | RWS       | start   | rws=ventilate                    |
| janelas abrir     | RWS       | start   | rws=window                       |
| janelas fechar    | RWS       | stop    | rws=all                          |
| refresh posição   | PAI       | start   | — (acorda o carro! bateria)      |

## Pegadinhas conhecidas

- **Sessão única Geely**: o backend compete com o app oficial — logar
  aqui desloga o My Geely (documentado pela comunidade).
- **`FUNCTIONS_DISCOVERY_TIMEOUT=60`** — o discovery do firebase-tools
  mata o serving.py em 10s; cold start dos imports estoura.
- **`python3.12` no venv** — firebase-tools procura exatamente esse
  binário; se o sistema só tem outra versão: `ln -s python3.X
  venv/bin/python3.12`.
- **403 nas callables** = invoker IAM não setado (passo 4).
- **Posição GPS vem criptografada** no status — chave ainda não
  extraída (backlog).
- `geely_request_otp` precisa de proof GeeTest — resolvido pelo
  usuário e passado no request (provider manual) ou por solver local
  (`GEELY_CAPTCHA_PROVIDER=solver`).
- Position refresh (`PAI`) acorda o carro — cuidado com poll agressivo
  (bateria 12V).
