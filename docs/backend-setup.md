# Backend setup — do zero até tudo rodando

Guia de configuração do backend para quem quer rodar o ecossistema
inteiro numa instalação própria. Cada app funciona de forma
independente — configure só os serviços do que você vai usar.

| componente | serviços necessários | plano mínimo |
|---|---|---|
| `dashcam` + `sentinel` | Firebase **RTDB**; opcional: **Hosting** (sentinel web), **App Distribution** (APK), Cloudflare Calls (TURN p/ 4G) | Spark (free) |
| `store` | bucket **GCS público** (não é Firebase Storage) | free (custo ~centavos) |
| `jelly-app` | Firestore, Functions gen2 Python, Cloud Scheduler, FCM, Auth (Google), App Distribution | **Blaze** (pay-as-you-go; functions/scheduler exigem) |
| `jelly-app/push-listener` | Docker em qualquer VM + service account do projeto | free |

## 1. Projeto Firebase

```bash
firebase login
firebase projects:create your-firebase-project --display-name "jelly"
cp .firebaserc.example .firebaserc          # default = seu project id
cp firebase.json.example firebase.json      # database+firestore+functions+hosting
```

Uma conta Firebase segura **todos** os apps — não precisa de um projeto
por app. Uma única `firebase login` (conta Google) cobre o setup
inteiro; para CI, veja "IAM" no fim.

## 2. RTDB — sentinela (dashcam ↔ sentinel)

1. Console → Realtime Database → Create Database, **Native/locked
   mode**, location `<region>` (ou mais perto). Spark serve —
   não é usado Auth nem Storage.
2. Deploy das rules (bearer = `cars/{carId}` aleatório):
   ```bash
   firebase deploy --only database
   ```
3. `cp dashcam/local.properties.example dashcam/local.properties` e
   ajuste `RTDB_URL=https://SEU-PROJETO-default-rtdb.firebaseio.com`.
4. `firebase/firebase.env` (a partir do `.example`): `RTDB_URL` +
   credenciais TURN — usado pelo `turn-refresh.sh`.
5. No carro: `firebase/provision-car.sh` builda+instala o dashcam já com
   um carId novo — ou o próprio app gera e mostra na tela.
6. **4G/TURN (opcional)**: Cloudflare → Calls → create App → copie
   App ID/Secret para `firebase.env`; `firebase/turn-refresh.sh
   --bootstrap` grava `config/turn`+`config/ice` no RTDB.

## 3. Jelly Store — bucket público GCS

A loja é `index.json` + APKs num bucket **público para leitura**.

```bash
gcloud config set project your-gcp-project
gcloud storage buckets create gs://your-appstore-bucket \
    --location=<region> --uniform-bucket-level-access
gcloud storage buckets add-iam-policy-binding gs://your-appstore-bucket \
    --member=allUsers --role=roles/storage.objectViewer
cp store.env.example store.env            # APPSTORE_GCLOUD_PROJECT + APPSTORE_BUCKET
cp store/local.properties.example store/local.properties
# STORE_INDEX_URL=https://storage.googleapis.com/your-appstore-bucket/index.json
```

Publicar: `./publish.sh dashcam` (cria o `index.json` na primeira vez).

## 4. jelly-app — Firestore + Functions + Auth + FCM

Esse é o único que exige **Blaze** (Functions gen2 + Scheduler).

1. **Firestore**: Console → Firestore → Create, Native mode,
   `<region>`. Rules+indexes:
   `firebase deploy --only firestore`.
2. **Auth**: Console → Authentication → Google provider ON. Registrar o
   SHA-1 da signing key do app (`firebase apps:android:sha:create`),
   senão o Google sign-in falha com `DEVELOPER_ERROR`.
3. **App Android**: `firebase apps:create android jelly
   --package-name dev.jelly.app` → `firebase apps:sdkconfig ANDROID
   <appId> -o jelly-app/app/android/app/google-services.json` → gerar
   `jelly-app/app/lib/firebase_options.dart` via `flutterfire configure`
   (ou adaptar o `.example`).
4. **Functions** (`jelly-app/functions`, Python 3.12): habilite as APIs
   (o `firebase deploy` pede automaticamente): `cloudfunctions`,
   `cloudscheduler`, `cloudbuild`, `run`, `artifactregistry`,
   `firestore`, `identitytoolkit`. Deploy:
   `firebase deploy --only functions` — o scheduler
   `poll_vehicles (*/5 * * * *)` cria o job do Cloud Scheduler sozinho.
5. **FCM**: zero config — `firebase_messaging` + Admin SDK multicast;
   o app registra o token em `geelyAccounts/{id}/fcmTokens`.
6. **App Distribution** (APKs para testers):
   `firebase appdistribution:distribute app-release.apk --app <appId>
   --groups testers`.
7. **push-listener**: `jelly-app/push-listener/RUNBOOK.md` — roda em
   qualquer VM com Docker; precisa de um service account JSON
   (Firestore read/write + FCM send). O service account padrão
   `firebase-adminsdk` do projeto funciona; para um dedicado:
   `roles/datastore.user` + `roles/firebase.growth` (FCM send).

## 5. Hosting (sentinel web, opcional)

```bash
cd sentinel && flutter build web && cd ..
firebase deploy --only hosting   # public = sentinel/build/web
```

## IAM — quem pode fazer o quê

| papel | uso |
|---|---|
| `roles/editor` | caminho simples: uma conta/CI faz `firebase deploy` de tudo + `gcloud` no bucket |
| granulares (least-privilege) | `roles/firebase.admin` (deploy hosting/rules/functions), `roles/run.admin` + `roles/cloudfunctions.admin` + `roles/cloudbuild.builds.editor` + `roles/artifactregistry.writer` (functions gen2), `roles/cloudscheduler.admin`, `roles/iam.serviceAccountUser` (actAs no SA das functions), `roles/storage.admin` (bucket), `roles/serviceusage.serviceUsageConsumer` |
| `roles/datastore.user` | service account do push-listener (Firestore) |
| conta de serviço `firebase-adminsdk*` | já criada pelo Firebase — Admin SDK completo (push-listener, scripts) |

Dicas:
- `gcloud auth application-default login` se algum script usar
  Application Default Credentials.
- O carro **nunca** fala com o GCP — só com RTDB (bearer `carId`),
  bucket público (GET) e Cloudflare (TURN). Nenhuma credencial vai no APK.
- Resumo dos arquivos de config por serviço: `AGENTS.md` → tabela
  "Config por instalação".
