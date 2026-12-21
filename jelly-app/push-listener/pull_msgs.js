'use strict';
globalThis.WebSocket = require('ws');
globalThis.XMLHttpRequest = require('xhr2');
Object.defineProperty(globalThis, 'navigator',
  { value: { userAgent: 'jelly-test (node)' }, configurable: true });
const T = require('@tencentcloud/chat');
const admin = require('firebase-admin');
admin.initializeApp({ credential: admin.credential.cert(
  JSON.parse(Buffer.from(process.env.GOOGLE_CREDENTIALS_B64,'base64').toString('utf8'))),
  projectId: process.env.FIREBASE_PROJECT_ID });
const db = admin.firestore();

async function fetchIm(secrets) {
  const rt = Date.now();
  const r = await fetch('https://m-lcmsam-us.geely.com/cidpsso/user/v3/info', {
    headers: { 'token': secrets.userToken, 'userid': secrets.userId,
      'User-Agent': 'geely/1.9.8 (iPhone; iOS 26.3.1; Scale/3.00)',
      'version':'1.9.8','countrycode':'BR','lang':'pt-BR',
      'requesttime': String(rt), 'requestid': `${rt}x` },
    signal: AbortSignal.timeout(20000) });
  return (await r.json()).data;
}

(async () => {
  const s = (await db.doc(`geelyAccounts/${process.env.GEELY_ACCOUNT}/secrets/credentials`).get()).data();
  const { imAccid, imToken } = await fetchIm(s);
  console.log('imAccid:', imAccid, 'imToken:', String(imToken).slice(0,40)+'…');
  const sdkAppId = Number(process.env.TIM_SDK_APP_ID || '0');
  if (!sdkAppId) throw new Error('TIM_SDK_APP_ID nao setado');
  const chat = T.create({ SDKAppID: sdkAppId });
  chat.setLogLevel(1);
  await new Promise((res, rej) => {
    chat.on(T.EVENT.SDK_READY, res);
    chat.login({ userID: imAccid, userSig: imToken }).catch(rej);
    setTimeout(() => rej(new Error('ready timeout')), 30000);
  });
  console.log('READY');
  // lista conversas
  try {
    const cl = await chat.getConversationList();
    console.log('conversas:', JSON.stringify(cl.data.conversationList.map(c =>
      ({id: c.conversationID, unread: c.unreadCount, last: c.lastMessage && c.lastMessage.lastTime}))).slice(0,2000));
  } catch(e) { console.log('convList err:', e.message); }
  // puxa histórico da conversa com o TSP
  for (const sender of ['os_api_112310260000006','os_api_112212100000001']) {
    try {
      const r = await chat.getMessageList({ conversationID: `C2C${sender}`, count: 5 });
      console.log(`\n=== C2C${sender}: ${r.data.messageList.length} msgs ===`);
      for (const m of r.data.messageList) {
        console.log('---', new Date(m.time*1000).toISOString(), 'type:', m.type,
          'payload:', JSON.stringify(m.payload).slice(0, 800));
      }
    } catch(e) { console.log(`${sender} err:`, e.message); }
  }
  process.exit(0);
})().catch(e => { console.error('FATAL', e); process.exit(1); });
