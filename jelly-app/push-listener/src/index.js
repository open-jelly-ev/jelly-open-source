'use strict';
/**
 * jelly-push-listener — ponte entre o push TIM (Tencent IM) da Geely e o
 * jelly-app: recebe Ge_PushBody em tempo real, grava em geelyEvents e dispara
 * FCM para os aparelhos da conta. Substituto headless do socket TIM que o app
 * oficial mantém vivo (e que morre com o app).
 *
 * Fluxo por conta Geely (geelyAccounts/{id}/secrets/credentials no Firestore):
 *   1. userToken (cidpsso) + userId + region
 *   2. GET m-lcmsam-<region>.geely.com/cidpsso/user/v3/info
 *      → data.imAccid ("os_api_<userId>") + data.imToken (o userSig do TIM)
 *   3. login TIM no SDKAppID (env TIM_SDK_APP_ID) → recebe C2C do sender
 *      os_api_112310260000006 ("Notice (Silent)", conta do TSP)
 *   4. parse Ge_PushBody → geelyEvents + FCM multicast
 *
 * Env: ver .env.example.
 */

const admin = require('firebase-admin');

// Shims pro SDK web rodar em Node. Em Node ≥21 WebSocket/navigator já
// existem nativos — com a WS nativa o login funciona mas os requests de
// roaming (getRoamingMessage) timeoutam; com o pacote `ws` funciona.
Object.defineProperty(globalThis, 'WebSocket',
  { value: require('ws'), configurable: true, writable: true });
if (typeof globalThis.XMLHttpRequest === 'undefined') {
  globalThis.XMLHttpRequest = require('xhr2');
}
Object.defineProperty(globalThis, 'navigator',
  { value: { userAgent: 'jelly-push-listener/0.1 (node)' },
    configurable: true });

const TencentCloudChat = require('@tencentcloud/chat');

// ---------------------------------------------------------------- config

const PROJECT_ID = process.env.FIREBASE_PROJECT_ID || 'your-firebase-project';
const TIM_SDK_APP_ID = Number(process.env.TIM_SDK_APP_ID || '0');
if (!TIM_SDK_APP_ID) throw new Error('TIM_SDK_APP_ID nao setado — ver .env.example');
const ACCOUNT_IDS = (process.env.ACCOUNT_IDS || '')
  .split(',').map(s => s.trim()).filter(Boolean); // vazio = todas
const PUSH_NOTIFY = process.env.PUSH_NOTIFY !== 'false';
const RELOAD_SEC = Number(process.env.RELOAD_SEC || '120');
const LOG_LEVEL = Number(process.env.TIM_LOG_LEVEL || '1');
const DRY_RUN = process.env.DRY_RUN === 'true';
const POLL_MSG_SEC = Number(process.env.POLL_MSG_SEC || '30');

// região Geely → sufixo do host lcmsam (m-lcmsam-{us,eu,kr}.geely.com)
const REGION_HOST_SUFFIX = { NA: 'us', EU: 'eu', KR: 'kr', APAC: 'kr' };

// ---------------------------------------------------------------- firebase

function initFirebase() {
  if (process.env.GOOGLE_CREDENTIALS_B64) {
    const json = Buffer.from(process.env.GOOGLE_CREDENTIALS_B64, 'base64').toString('utf8');
    admin.initializeApp({
      credential: admin.credential.cert(JSON.parse(json)),
      projectId: PROJECT_ID,
    });
  } else {
    // GOOGLE_APPLICATION_CREDENTIALS apontando pro arquivo, ou ADC do ambiente
    admin.initializeApp({ projectId: PROJECT_ID });
  }
  return admin.firestore();
}

const db = initFirebase();

// ------------------------------------------------------------------------

// ------------------------------------------------------------- geely REST

/** GET user/v3/info no host lcmsam da região — devolve imAccid+imToken. */
async function fetchImCredentials(secrets) {
  const suffix = REGION_HOST_SUFFIX[(secrets.region || 'NA').toUpperCase()];
  if (!suffix) throw new Error(`região sem host lcmsam: ${secrets.region}`);
  const host = `m-lcmsam-${suffix}.geely.com`;
  const rt = Date.now();
  const res = await fetch(`https://${host}/cidpsso/user/v3/info`, {
    headers: {
      'Content-Type': 'application/json',
      'User-Agent': 'geely/1.9.8 (iPhone; iOS 26.3.1; Scale/3.00)',
      'version': '1.9.8',
      'devicename': 'jelly-push-listener',
      'model': 'iPhone',
      'system-flag': '1',
      'systemversion': '26.3.1',
      'countrycode': 'BR',
      'accept-language': 'pt-BR',
      'lang': 'pt-BR',
      'token': secrets.userToken,
      'userid': secrets.userId,
      'requesttime': String(rt),
      'requestid': `${rt}${Math.random().toString(16).slice(2, 14)}`,
    },
    signal: AbortSignal.timeout(20000),
  });
  const j = await res.json();
  const data = j.data || {};
  if (!data.imAccid || !data.imToken) {
    throw new Error(`user/v3/info sem imAccid/imToken (code=${j.code})`);
  }
  return { imAccid: data.imAccid, imToken: data.imToken };
}

// ------------------------------------------------------------- firestore/fcm

async function logEvent(accountId, vin, body) {
  const doc = {
    accountId,
    vin: vin || null,
    type: 'tim_push',
    serviceId: body.serviceId || null,
    sessionId: body.sessionId || null,
    operationResult: body.operationResult,
    description: body.description || null,
    descriptionCode: body.descriptionCode || null,
    title: body.title || null,
    raw: body._rawB64 || null,
    createdAt: admin.firestore.FieldValue.serverTimestamp(),
  };
  await db.collection('geelyEvents').add(doc);
  if (vin) {
    await db.collection('vehicles').doc(vin).set({
      status: { lastPushAt: admin.firestore.FieldValue.serverTimestamp(),
                lastPushServiceId: body.serviceId || null,
                lastPushOperationResult: body.operationResult },
    }, { merge: true }).catch(() => {});
  }
}

async function notify(accountId, title, body) {
  if (!PUSH_NOTIFY || DRY_RUN) return;
  const snap = await db.collection('geelyAccounts').doc(accountId)
    .collection('fcmTokens').get();
  const tokens = snap.docs.map(d => d.get('token')).filter(Boolean);
  if (!tokens.length || !title) return;
  const resp = await admin.messaging().sendEachForMulticast({
    tokens,
    notification: { title, body: body || undefined },
  });
  // poda tokens mortos (mesma regra do poller)
  resp.responses.forEach((r, i) => {
    const code = r.error && r.error.code;
    if (code === 'messaging/registration-token-not-registered'
        || code === 'messaging/invalid-argument') {
      snap.docs.forEach(d => {
        if (d.get('token') === tokens[i]) d.ref.delete().catch(() => {});
      });
    }
  });
}

// ------------------------------------------------------------- TIM session

class AccountListener {
  constructor(accountId) {
    this.accountId = accountId;
    this.chat = null;
    this.ready = false;
    this.backoff = 5; // s
    this.stopped = false;
    this.secretsFingerprint = null;
    this.seen = new Set();           // dedup de mensagens processadas
    this.watermarks = new Map();     // convID -> last message time (ms)
    this.tspConvs = [                // senders TSP conhecidos
      'C2Cos_api_112310260000006',   // resultados de comando + status
      'C2Cos_api_112212100000001',   // alertas espontâneos (RCDS, PARK)
    ];
    this._pollTimer = null;
  }

  /** Um ciclo de polling. Em Node, a sessão TIM degenera ~15s após o login
   * (o long-poll auxiliar do SDK web não roda fora do browser — aí os
   * requests de roaming começam a timeoutar). Estratégia: sessão efêmera
   * — login → pull → logout a cada ciclo. O imToken é cacheado; só refaz
   * user/v3/info quando expira. */
  async tick() {
    if (this.stopped || this._busy) return;
    this._busy = true;
    try {
      await this.connect();
      await this.pollHistory();
      this.backoff = 5;
    } catch (e) {
      console.warn(`[${this.accountId}] tick falhou: ${e.message} — retry em ${this.backoff}s`);
      await sleep(this.backoff * 1000);
      this.backoff = Math.min(this.backoff * 2, 300);
    } finally {
      this.dropSession();
      this._busy = false;
    }
  }

  async connect() {
    if (!this._imCreds) {
      const secrets = (await db.collection('geelyAccounts')
        .doc(this.accountId).collection('secrets').doc('credentials')
        .get()).data();
      if (!secrets || !secrets.userToken || !secrets.userId) {
        throw new Error('secrets/credentials ausente ou sem userToken/userId');
      }
      this._imCreds = await fetchImCredentials(secrets);
    }
    await this.login(this._imCreds.imAccid, this._imCreds.imToken);
    this.ready = true;
    console.log(`[${this.accountId}] TIM ready como ${this._imCreds.imAccid}`);
  }

  dropSession() {
    this.ready = false;
    const chat = this.chat;
    this.chat = null;
    if (chat) try { chat.logout(); } catch (_) {}
  }

  login(userID, userSig) {
    return new Promise((resolve, reject) => {
      let resolved = false;
      const chat = TencentCloudChat.create({ SDKAppID: TIM_SDK_APP_ID });
      chat.setLogLevel(LOG_LEVEL);
      this.chat = chat;

      chat.on(TencentCloudChat.EVENT.SDK_READY, () => {
        if (!resolved) { resolved = true; resolve(); }
      });
      chat.on(TencentCloudChat.EVENT.SDK_NOT_READY,
        () => { this.dropSession(); });
      chat.on(TencentCloudChat.EVENT.KICKED_OUT, (e) => {
        const t = (e.data && e.data.type) || '?';
        console.warn(`[${this.accountId}] KICKED_OUT (${t})`);
        if (t === 'userSigExpired') this._imCreds = null; // refaz user/v3/info
        this.dropSession();
      });
      chat.on(TencentCloudChat.EVENT.ERROR, (e) => {
        console.warn(`[${this.accountId}] TIM error: ${JSON.stringify(e.data)}`);
      });
      chat.on(TencentCloudChat.EVENT.MESSAGE_RECEIVED,
        (e) => this.onMessages(e.data).catch(err =>
          console.warn(`[${this.accountId}] handler: ${err.message}`)));
      chat.on(TencentCloudChat.EVENT.NET_STATE_CHANGE, (e) => {
        if (e.data && e.data.state === 'disconnected') this.dropSession();
      });

      chat.login({ userID, userSig }).catch((e) => {
        // userSig ruim → força refetch no próximo ciclo
        if (/userSig|6208|6200|6206/i.test(String(e && e.message))) {
          this._imCreds = null;
        }
        reject(e);
      });
      setTimeout(() => reject(new Error('login/SDK_READY timeout')), 45000);
    });
  }

  async onMessages(messages) {
    for (const msg of messages || []) {
      const from = msg.from || '';
      if (!from.startsWith('os_api_')) continue; // só pushes do TSP
      for (const body of extractBodies(msg)) {
        const key = body._id || `${body.sessionId}:${body.operationResult}`;
        if (this.seen.has(key)) continue;
        this.seen.add(key);
        if (this.seen.size > 1000) {
          this.seen = new Set([...this.seen].slice(-500));
        }
        console.log(`[${this.accountId}] push ${body.serviceId || '?'} ` +
          `op=${body.operationResult} ${body.descriptionCode || ''} ` +
          `${body.description || body.title || ''}`);
        if (DRY_RUN) continue;
        await logEvent(this.accountId, body.vin, body);
        // description já vem localizada pelo TSP — vira a notificação direto.
        // RVS ("status data has been updated") é muito frequente: loga, não notifica.
        if (body.description && body.serviceId !== 'RVS') {
          await notify(this.accountId,
            body.title || body.serviceId || 'Geely', body.description);
        }
      }
    }
  }

  /** Watermark+poll do histórico C2C — o realtime MESSAGE_RECEIVED nem
   * sempre entrega pra instância web; o histórico é autoritativo. */
  async pollHistory() {
    if (!this.chat || !this.ready) return;
    let convs = this.tspConvs;
    try {
      const cl = await this.chat.getConversationList();
      const live = (cl.data.conversationList || [])
        .map(c => c.conversationID)
        .filter(id => /^C2Cos_api_\d+$/.test(id));
      convs = [...new Set([...convs, ...live])];
      this.tspConvs = convs;
    } catch (_) { /* lista vazia é ok no início */ }
    for (const convID of convs) {
      // getMessageList pode stallar numa sessão doente — 1 retry curto,
      // depois propaga pro tick (que derruba e reloga no próximo ciclo)
      let r = null;
      for (let attempt = 0; attempt < 2 && !r; attempt++) {
        try {
          r = await this.chat.getMessageList({
            conversationID: convID, count: 10 });
        } catch (e) {
          if (attempt) throw e;
          await sleep(2000);
        }
      }
      const msgs = r.data.messageList || [];
      if (!msgs.length) continue;
      const latest = Math.max(...msgs.map(m => (m.time || 0) * 1000));
      if (!this.watermarks.has(convID)) {
        // primeira leitura: seed no mais recente — só pushes futuros notificam
        this.watermarks.set(convID, latest);
        continue;
      }
      const watermark = this.watermarks.get(convID);
      const fresh = msgs.filter(m => (m.time || 0) * 1000 > watermark);
      if (fresh.length) {
        this.watermarks.set(convID, latest);
        for (const m of fresh.sort((a, b) => a.time - b.time)) {
          await this.onMessages([m]);
        }
      }
    }
  }

  stop() {
    this.stopped = true;
    this.dropSession();
  }
}

/**
 * Extrai o evento Geely de uma TIM message. O TSP manda TIMCustomElem com
 * `payload.extension` = string JSON contendo:
 *   textContent  — descrição localizada ("[My Geely]Carga concluída")
 *   title        — título localizado ("Lembrete estado de carga")
 *   carMessageMap — string JSON interna:
 *     { brand, code (serviceId), description, descriptionCode,
 *       feature: { sessionId }, messageTime, noticeType,
 *       operationResult, title, titleCode, userId, vin }
 * Confirmado empiricamente em c2c_os_api_112310260000006 (comandos/status)
 * e c2c_os_api_112212100000001 (alertas: RCDS, PARK).
 */
function extractBodies(msg) {
  const out = [];
  // TIMCustomElem: payload = {data, description, extension} direto;
  // msgs compostas podem vir como payload.elements[].content
  const elems = (msg.payload && msg.payload.elements) || [msg.payload];
  for (const el of elems) {
    const c = (el && el.content) || el || {};
    const extRaw = c.extension;
    if (!extRaw) continue;
    try {
      const ext = typeof extRaw === 'string' ? JSON.parse(extRaw) : extRaw;
      const cm = ext.carMessageMap ? JSON.parse(ext.carMessageMap) : {};
      out.push({
        vin: cm.vin || null,
        serviceId: cm.code || null,
        sessionId: (cm.feature && cm.feature.sessionId) || null,
        operationResult: cm.operationResult != null ? Number(cm.operationResult) : null,
        description: (cm.description || ext.textContent || '').replace(/^\[.*?\]\s*/, '') || null,
        descriptionCode: cm.descriptionCode || null,
        title: ext.title || cm.title || null,
        noticeType: cm.noticeType ?? null,
        messageTime: cm.messageTime || (msg.time ? msg.time * 1000 : null),
        _id: msg.ID || `${msg.time}:${cm.code}`,
      });
    } catch (_) {
      console.log(`[push raw] ${JSON.stringify(c).slice(0, 300)}`);
    }
  }
  return out;
}

// ---------------------------------------------------------------- main

const listeners = new Map(); // accountId -> AccountListener

async function reconcile() {
  let ids = ACCOUNT_IDS;
  if (!ids.length) {
    const snap = await db.collection('geelyAccounts').get();
    ids = snap.docs.map(d => d.id);
  }
  for (const id of ids) {
    if (!listeners.has(id)) {
      const l = new AccountListener(id);
      listeners.set(id, l);
      l._timer = setInterval(() => l.tick().catch(() => {}),
        POLL_MSG_SEC * 1000);
      l.tick().catch(e => console.warn(`[${id}] tick: ${e.message}`));
    }
  }
  // remove contas deletadas
  for (const [id, l] of listeners) {
    if (!ids.includes(id)) {
      clearInterval(l._timer);
      l.stop();
      listeners.delete(id);
    }
  }
}

function sleep(ms) { return new Promise(r => setTimeout(r, ms)); }

async function main() {
  console.log(`jelly-push-listener — projeto ${PROJECT_ID}, ` +
    `SDKAppID ${TIM_SDK_APP_ID}, notify=${PUSH_NOTIFY}, dry=${DRY_RUN}`);
  await reconcile();
  setInterval(() => reconcile().catch(e =>
    console.warn(`reconcile: ${e.message}`)), RELOAD_SEC * 1000);
}

process.on('SIGTERM', () => { for (const l of listeners.values()) l.stop(); process.exit(0); });
process.on('SIGINT', () => { for (const l of listeners.values()) l.stop(); process.exit(0); });

main().catch(e => { console.error('fatal:', e); process.exit(1); });
