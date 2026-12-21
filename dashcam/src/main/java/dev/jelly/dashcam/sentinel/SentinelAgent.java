package dev.jelly.dashcam.sentinel;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import android.util.Log;

import dev.jelly.dashcam.ClipStore;
import dev.jelly.dashcam.GlPipeline;

import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.IceCandidate;
import org.webrtc.PeerConnection;
import org.webrtc.SessionDescription;

import java.io.File;
import java.io.FileInputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Sentinela: mantém o carro acessível via Firebase RTDB.
 *
 * Layout dos dados:
 *   cars/{carId}/status        = {net, ts, feedAlive, streaming}  (carro escreve)
 *   cars/{carId}/command       = {id, type, callId?, force?, base?, locked?}  (celular)
 *   cars/{carId}/commandAck    = {id, result, detail, ts}         (carro escreve)
 *   cars/{carId}/frames/latest = {b64, ts}                        (carro escreve)
 *   cars/{carId}/calls/{callId}/{offer,answer,ice/{car,phone}}    (WebRTC)
 *   cars/{carId}/config/ice    = [{urls,username?,credential?}]   (ICE extra/TURN)
 *   cars/{carId}/clips/{base}  = {file,ts,size,sha256,lat?,lon?,durMs,locked}
 *   cars/{carId}/thumbs/{base} = {b64, ts}                        (thumb 320px)
 *   cars/{carId}/incidents/{ts}= {ts, reason}                     (auto-lock)
 *
 * Sem Firebase Auth: o carId de 128 bits funciona como bearer secret —
 * as rules negam listagem de cars/ e só liberam o próprio nó.
 *
 * Ciclo de vida: sobe junto com o RecorderService (o GlPipeline só existe
 * com a gravação ativa); para junto no stop.
 */
public final class SentinelAgent {
    private static final String TAG = "Sentinel";
    private static final String PREFS = "sentinel";
    private static final int OFFER_WAIT_MS = 20_000;
    private static final long CMD_MAX_AGE_MS = 60_000;
    /** Renova a credencial TURN quando faltar menos que isso para expirar. */
    private static final long TURN_REFRESH_MARGIN_MS = 6 * 3_600_000;
    /** Se config/turn ainda não existe, re-ler a cada N heartbeats. */
    private static final int TURN_REPOLL_BEATS = 20;

    private final Context ctx;
    private final GlPipeline pipeline;
    private final RtdbClient rtdb = new RtdbClient(SentinelConfig.RTDB_URL);
    /** status/heartbeat/TURN — pode atrasar em rede ruim sem travar comandos. */
    private final ScheduledExecutorService worker =
            Executors.newSingleThreadScheduledExecutor();
    /** comandos e acks — fila separada para não ficar atrás do heartbeat. */
    private final ExecutorService cmdWorker = Executors.newSingleThreadExecutor();
    private final SharedPreferences prefs;
    private final String carId;
    private final NetMonitor netMonitor;
    private final FrameCapture frameCapture;

    private volatile boolean running;
    private volatile boolean stopRequested;
    private volatile boolean starting;
    private Thread sseThread;
    private Thread hbThread;
    private volatile RtcSession session;
    private Thread iceThread;
    private final RtdbClient.Sse cmdSse = new RtdbClient.Sse();
    private volatile RtdbClient.Sse iceSse;
    private ClipHttpServer clipServer;
    private final ClipIndex clipIndex = new ClipIndex(ClipStore.baseDir());
    private String lastCmdId = "";
    private String turnKeyId;
    private String turnToken;
    private int turnPollCounter;

    public SentinelAgent(Context ctx, GlPipeline pipeline) {
        this.ctx = ctx;
        this.pipeline = pipeline;
        this.prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.carId = loadOrCreateCarId();
        this.netMonitor = new NetMonitor(ctx, new NetMonitor.Listener() {
            @Override
            public void onNet(String state) {
                pushStatus();
                // Socket do SSE morre silenciosamente na troca de rede —
                // fecha para o sseLoop reconectar na rede nova já
                cmdSse.close();
            }
        });
        this.frameCapture = new FrameCapture(pipeline);
    }

    public String carId() {
        return carId;
    }

    // ------------------------------------------------------------ lifecycle

    public void start() {
        if (running) {
            return;
        }
        running = true;
        netMonitor.start();
        submit(worker, new Runnable() {
            @Override
            public void run() {
                try {
                    rtdb.put("cars/" + carId + "/meta",
                            "{\"created\":" + System.currentTimeMillis()
                                    + ",\"platform\":\"jelly-dashcam\"}");
                } catch (Exception e) {
                    Log.w(TAG, "meta: " + e.getMessage());
                }
            }
        });
        submit(worker, new Runnable() {
            @Override
            public void run() {
                loadTurnKey();
            }
        });
        try {
            clipServer = new ClipHttpServer(
                    SentinelConfig.CLIP_HTTP_PORT, carId, ClipStore.baseDir());
            clipServer.start();
        } catch (Exception e) {
            Log.w(TAG, "clip http: " + e.getMessage());
        }
        submit(worker, new Runnable() {
            @Override
            public void run() {
                syncClips();
            }
        });
        hbThread = new Thread(new Runnable() {
            @Override
            public void run() {
                heartbeatLoop();
            }
        }, "SentinelHB");
        hbThread.start();
        sseThread = new Thread(new Runnable() {
            @Override
            public void run() {
                sseLoop();
            }
        }, "SentinelSSE");
        sseThread.start();
        Log.i(TAG, "sentinel start, carId=" + carId.substring(0, 8) + "…");
    }

    public void stop() {
        running = false;
        stopRequested = true;
        netMonitor.stop();
        RtcSession s = session;
        if (s != null) {
            s.close("agent stop");
        }
        // close() das conexões desbloqueia o readLine do SSE
        cmdSse.close();
        RtdbClient.Sse ice = iceSse;
        if (ice != null) {
            ice.close();
        }
        if (hbThread != null) {
            hbThread.interrupt();
        }
        if (sseThread != null) {
            sseThread.interrupt(); // acorda o sleep do backoff
        }
        ClipHttpServer cs = clipServer;
        if (cs != null) {
            cs.stop();
            clipServer = null;
        }
        frameCapture.stop();
        worker.shutdownNow();
        cmdWorker.shutdownNow();
    }

    /** submit tolerante a shutdown — callbacks tardios não derrubam o processo. */
    private void submit(ExecutorService ex, Runnable r) {
        try {
            ex.submit(r);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            Log.w(TAG, "submit após shutdown — ignorado");
        }
    }

    private String loadOrCreateCarId() {
        String id = prefs.getString("car_id", null);
        if (id == null || id.length() != 32) {
            byte[] b = new byte[16];
            new SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder(32);
            for (byte x : b) {
                sb.append(String.format("%02x", x));
            }
            id = sb.toString();
            prefs.edit().putString("car_id", id).apply();
        }
        return id;
    }

    // ------------------------------------------------------------ heartbeat

    private void heartbeatLoop() {
        while (running) {
            pushStatus();
            submit(worker, new Runnable() {
                @Override
                public void run() {
                    maybeRefreshTurn();
                }
            });
            try {
                Thread.sleep(SentinelConfig.HEARTBEAT_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void pushStatus() {
        final boolean streaming = session != null && session.isConnected();
        final String net = netMonitor.current();
        final boolean feed = System.nanoTime() - pipeline.lastFrameNanos()
                < SentinelConfig.FEED_STALE_MS * 1_000_000L;
        final String localIp = ClipHttpServer.localIpv4();
        final int httpPort = clipServer != null ? clipServer.port() : 0;
        submit(worker, new Runnable() {
            @Override
            public void run() {
                try {
                    rtdb.put("cars/" + carId + "/status",
                            "{\"net\":\"" + net + "\",\"ts\":" + System.currentTimeMillis()
                                    + ",\"feedAlive\":" + feed + ",\"streaming\":" + streaming
                                    + (localIp != null ? ",\"localIp\":\"" + localIp + "\"" : "")
                                    + ",\"httpPort\":" + httpPort + "}");
                } catch (Exception e) {
                    Log.w(TAG, "status: " + e.getMessage());
                }
            }
        });
    }

    // ------------------------------------------------------------ clip index

    /** Publica cars/{carId}/incidents/{ts} = {ts, reason} (auto-lock). */
    public void publishIncident(final String reason, final long ts) {
        submit(worker, new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject o = new JSONObject();
                    o.put("ts", ts);
                    o.put("reason", reason);
                    rtdb.put("cars/" + carId + "/incidents/" + ts, o.toString());
                } catch (Exception e) {
                    Log.w(TAG, "incident: " + e.getMessage());
                }
            }
        });
    }

    /** Re-sincroniza o índice de clips com o RTDB (roda no worker). */
    public void notifyClipsChanged() {
        submit(worker, new Runnable() {
            @Override
            public void run() {
                syncClips();
            }
        });
    }

    /**
     * Diff disco × RTDB: publica clips/{base}+thumbs/{base} novos e remove
     * os que saíram do disco (rotação por cap). thumbs ficam no RTDB para a
     * galeria remota funcionar no 4G; o MP4 em si só sai pelo ClipHttpServer.
     */
    private void syncClips() {
        try {
            List<ClipIndex.Entry> entries = clipIndex.sync();
            Set<String> local = new HashSet<String>();
            for (ClipIndex.Entry e : entries) {
                local.add(e.base);
            }
            Set<String> remote = new HashSet<String>();
            Map<String, Boolean> remoteLocked = new HashMap<String, Boolean>();
            String raw = rtdb.get("cars/" + carId + "/clips");
            if (raw != null && !"null".equals(raw)) {
                JSONObject all = new JSONObject(raw);
                Iterator<String> keys = all.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    remote.add(k);
                    JSONObject rj = all.optJSONObject(k);
                    remoteLocked.put(k, rj != null && rj.optBoolean("locked"));
                }
            }
            for (ClipIndex.Entry e : entries) {
                Boolean rl = remoteLocked.get(e.base);
                if (rl != null && rl == e.locked) {
                    continue; // já publicado e flag igual
                }
                rtdb.put("cars/" + carId + "/clips/" + e.base, e.toJson());
                if (rl == null) {
                    File thumb = clipIndex.thumbFile(e.base);
                    if (thumb != null) {
                        byte[] tb = readAll(thumb);
                        if (tb != null) {
                            rtdb.put("cars/" + carId + "/thumbs/" + e.base,
                                    "{\"b64\":\"" + Base64.encodeToString(tb, Base64.NO_WRAP)
                                            + "\",\"ts\":" + e.ts + "}");
                        }
                    }
                }
            }
            for (String base : remote) {
                if (!local.contains(base)) {
                    rtdb.delete("cars/" + carId + "/clips/" + base);
                    rtdb.delete("cars/" + carId + "/thumbs/" + base);
                }
            }
            Log.i(TAG, "clips sync: " + local.size() + " locais, " + remote.size() + " remotos");
            // Clip recém-fechado tem mtime < STABLE_MS e foi pulado —
            // re-synca quando ele assentar (senão só apareceria no
            // próximo clip, ~3min depois)
            if (clipIndex.skippedFresh() > 0 && running) {
                try {
                    worker.schedule(new Runnable() {
                        @Override
                        public void run() {
                            syncClips();
                        }
                    }, 15, TimeUnit.SECONDS);
                } catch (java.util.concurrent.RejectedExecutionException e) {
                    Log.w(TAG, "re-sync após shutdown — ignorado");
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "syncClips: " + e.getMessage());
        }
    }

    private static byte[] readAll(File f) {
        try {
            FileInputStream in = new FileInputStream(f);
            try {
                byte[] b = new byte[(int) f.length()];
                int off = 0;
                while (off < b.length) {
                    int n = in.read(b, off, b.length - off);
                    if (n < 0) {
                        break;
                    }
                    off += n;
                }
                return off == b.length ? b : null;
            } finally {
                in.close();
            }
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------ TURN creds

    /** Lê cars/{carId}/config/turn (key pair do Cloudflare) para cache. */
    private void loadTurnKey() {
        try {
            String raw = rtdb.get("cars/" + carId + "/config/turn");
            if (raw != null && !"null".equals(raw)) {
                JSONObject o = new JSONObject(raw);
                turnKeyId = o.getString("keyId");
                turnToken = o.getString("token");
                Log.i(TAG, "config/turn carregado (keyId " + turnKeyId.substring(0, 8) + "…)");
            }
        } catch (Exception e) {
            Log.w(TAG, "config/turn: " + e.getMessage());
        }
    }

    /**
     * Mantém config/ice sempre fresco: se falta <TURN_REFRESH_MARGIN para
     * expirar, minta credencial nova na API do Cloudflare e republica.
     * Sem config/turn → no-op (STUN só, ou config/ice estático manual).
     */
    private void maybeRefreshTurn() {
        if (turnKeyId == null || turnToken == null) {
            if (++turnPollCounter >= TURN_REPOLL_BEATS) {
                turnPollCounter = 0;
                loadTurnKey();
            }
            return;
        }
        try {
            String raw = rtdb.get("cars/" + carId + "/config/iceExp");
            long exp = (raw == null || "null".equals(raw)) ? 0 : Long.parseLong(raw.trim());
            if (exp > System.currentTimeMillis() + TURN_REFRESH_MARGIN_MS) {
                return; // ainda válida
            }
            TurnClient cred = TurnClient.generate(turnKeyId, turnToken);
            rtdb.put("cars/" + carId + "/config/ice", cred.iceServersJson);
            rtdb.put("cars/" + carId + "/config/iceExp", String.valueOf(cred.expiresAtMs));
            Log.i(TAG, "TURN renovado, expira em " + cred.expiresAtMs);
        } catch (Exception e) {
            Log.w(TAG, "TURN refresh: " + e.getMessage());
        }
    }

    // ------------------------------------------------------ command channel

    private void sseLoop() {
        long backoff = SentinelConfig.SSE_RETRY_MIN_MS;
        while (running) {
            long started = System.currentTimeMillis();
            try {
                // Resync: comando pendente pode ter chegado na janela offline
                String pending = rtdb.get("cars/" + carId + "/command");
                if (pending != null && !"null".equals(pending)) {
                    onCommand(pending);
                }
                rtdb.listen("cars/" + carId + "/command", new RtdbClient.SseListener() {
                    @Override
                    public void onEvent(String event, String path, String data) {
                        // Só o objeto inteiro (path "/") é comando novo; writes
                        // do próprio carro em subcampos não re-disparam
                        if ("/".equals(path) && data != null && !"null".equals(data)) {
                            onCommand(data);
                        } else if ("/".equals(path) && "null".equals(data)) {
                            lastCmdId = "";
                        }
                    }

                    @Override
                    public void onError(Exception e) {
                        Log.w(TAG, "command SSE: " + e.getMessage());
                    }
                }, cmdSse);
                // Só reseta o backoff se o listen durou — um retorno rápido
                // (EOF/erro de formato) é falha e merece backoff como exceção
                if (System.currentTimeMillis() - started > SentinelConfig.HEARTBEAT_MS) {
                    backoff = SentinelConfig.SSE_RETRY_MIN_MS;
                } else {
                    try {
                        Thread.sleep(backoff);
                    } catch (InterruptedException ie) {
                        return;
                    }
                    backoff = Math.min(backoff * 2, SentinelConfig.SSE_RETRY_MAX_MS);
                }
            } catch (Exception e) {
                if (!running) {
                    return;
                }
                Log.w(TAG, "sseLoop: " + e.getMessage() + " — retry em " + backoff + "ms");
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException ie) {
                    return;
                }
                backoff = Math.min(backoff * 2, SentinelConfig.SSE_RETRY_MAX_MS);
            }
        }
    }

    private void onCommand(final String raw) {
        submit(cmdWorker, new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject cmd = new JSONObject(raw);
                    String id = cmd.optString("id", "");
                    if (id.isEmpty() || id.equals(lastCmdId)) {
                        return;
                    }
                    // Comandos velhos ficam no nó — sem este corte, um reboot do
                    // app reexecutaria um stream_start de horas atrás.
                    long ts = cmd.optLong("ts", 0);
                    if (ts > 0 && System.currentTimeMillis() - ts > CMD_MAX_AGE_MS) {
                        Log.i(TAG, "ignorando comando velho (" + id + ")");
                        lastCmdId = id;
                        return;
                    }
                    lastCmdId = id;
                    String type = cmd.optString("type", "");
                    Log.i(TAG, "command " + type + " (" + id + ")");
                    if ("frame".equals(type)) {
                        handleFrame(id);
                    } else if ("stream_start".equals(type)) {
                        handleStreamStart(id, cmd.optString("callId", ""),
                                cmd.optBoolean("force", false));
                    } else if ("stream_stop".equals(type)) {
                        handleStreamStop(id);
                    } else if ("clip_lock".equals(type)) {
                        handleClipLock(id, cmd.optString("base", ""),
                                cmd.optBoolean("locked", true));
                    } else {
                        ack(id, "err", "tipo desconhecido: " + type);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "onCommand: " + e.getMessage());
                }
            }
        });
    }

    private void ack(String id, String result, String detail) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("result", result);
            o.put("detail", detail == null ? "" : detail);
            o.put("ts", System.currentTimeMillis());
            rtdb.put("cars/" + carId + "/commandAck", o.toString());
        } catch (Exception e) {
            Log.w(TAG, "ack: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------- commands

    private void handleFrame(final String id) {
        if (!pipeline.isInputAttached()) {
            ack(id, "err", "feed EVS desconectado");
            return;
        }
        frameCapture.captureJpeg(new FrameCapture.Callback() {
            @Override
            public void onFrame(byte[] jpeg) {
                worker.submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            JSONObject o = new JSONObject();
                            o.put("b64", Base64.encodeToString(jpeg, Base64.NO_WRAP));
                            o.put("ts", System.currentTimeMillis());
                            o.put("net", netMonitor.current());
                            rtdb.put("cars/" + carId + "/frames/latest", o.toString());
                            ack(id, "ok", "frame " + jpeg.length + " B");
                        } catch (Exception e) {
                            ack(id, "err", "upload: " + e.getMessage());
                        }
                    }
                });
            }

            @Override
            public void onError(String reason) {
                ack(id, "err", reason);
            }
        });
    }

    private void handleStreamStart(final String id, final String callId, final boolean force) {
        if (callId.isEmpty()) {
            ack(id, "err", "sem callId");
            return;
        }
        RtcSession old = session;
        if (starting || (old != null && old.isConnected())) {
            ack(id, "err", "já streaming");
            return;
        }
        if (old != null) {
            // Sessão zumbi: o celular morreu/trocou de rede sem stream_stop
            // e o ICE já caiu (DISCONNECTED zera isConnected). Libera p/ a
            // nova chamada assumir — o onClosed antigo não apaga a nova.
            Log.i(TAG, "takeover: sessão anterior não-conectada");
            old.close("substituída por novo stream_start");
        }
        String net = netMonitor.current();
        if ("offline".equals(net)) {
            ack(id, "err", "carro offline");
            return;
        }
        if ("tbox".equals(net) && !force) {
            ack(id, "denied", "4G requer force=true");
            return;
        }
        if (!pipeline.isInputAttached()) {
            ack(id, "err", "feed EVS desconectado");
            return;
        }
        stopRequested = false;
        starting = true;
        final int bitrate = "wifi".equals(net)
                ? SentinelConfig.BITRATE_WIFI : SentinelConfig.BITRATE_CELL;
        final Signaling sig = new Signaling(rtdb, carId, callId);
        final List<PeerConnection.IceServer> iceServers = loadIceServers();
        // "accepted" já destrava a espera do celular — o "ok" real vem de
        // calls/{callId}/connected quando o ICE estabelecer
        ack(id, "accepted", "sessão montando");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    SessionDescription offer = waitOffer(sig);
                    if (offer == null) {
                        ack(id, "err", stopRequested ? "cancelado"
                                : "offer não chegou em " + OFFER_WAIT_MS + "ms");
                        return;
                    }
                    final RtcSession[] self = new RtcSession[1];
                    RtcSession s = new RtcSession(ctx, pipeline, sig, iceServers,
                            bitrate, SentinelConfig.STREAM_MAX_FPS, new RtcSession.Listener() {
                        @Override
                        public void onConnected() {
                            pushStatus();
                        }

                        @Override
                        public void onClosed(String reason) {
                            // Takeover: se outra sessão já assumiu `session`,
                            // não apagar a referência nem o ICE listener dela.
                            if (self[0] == null || session == self[0]) {
                                session = null;
                                stopIceListener();
                            }
                            sig.destroy(); // limpa o calls/{callId} desta sessão
                            pushStatus();
                        }
                    });
                    self[0] = s;
                    session = s;
                    if (stopRequested) {
                        // stop chegou enquanto a sessão era montada
                        s.close("cancelado antes do start");
                        return;
                    }
                    s.start(offer);
                    startIceListener(sig);
                } catch (Exception e) {
                    Log.e(TAG, "stream_start", e);
                    ack(id, "err", e.getMessage());
                } finally {
                    starting = false;
                }
            }
        }, "RtcSession").start();
    }

    private SessionDescription waitOffer(Signaling sig) throws Exception {
        long deadline = System.currentTimeMillis() + OFFER_WAIT_MS;
        while (!stopRequested && running && System.currentTimeMillis() < deadline) {
            SessionDescription o = sig.readOffer();
            if (o != null) {
                return o;
            }
            Thread.sleep(1_000);
        }
        return null; // timeout ou stream_stop durante a espera
    }

    /** clip_lock {base, locked} — trava/destrava clip contra a rotação. */
    private void handleClipLock(String id, String base, boolean locked) {
        if (base.isEmpty() || !base.matches("[A-Za-z0-9_]+")) {
            ack(id, "err", "base inválida");
            return;
        }
        if (!ClipStore.setLocked(base, locked)) {
            ack(id, "err", "clip não encontrado: " + base);
            return;
        }
        syncClips(); // republica clips/{base}.locked já na resposta
        ack(id, "ok", (locked ? "travado " : "destravado ") + base);
    }

    private void handleStreamStop(String id) {
        stopRequested = true;
        RtcSession s = session;
        if (s == null) {
            ack(id, "ok", "nada a parar");
            return;
        }
        s.close("comando remoto");
        ack(id, "ok", "stream encerrado");
    }

    private List<PeerConnection.IceServer> loadIceServers() {
        List<PeerConnection.IceServer> out = new ArrayList<PeerConnection.IceServer>();
        out.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer());
        try {
            String raw = rtdb.get("cars/" + carId + "/config/ice");
            if (raw != null && !"null".equals(raw)) {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject s = arr.getJSONObject(i);
                    List<String> urls = new ArrayList<String>();
                    Object u = s.opt("urls");
                    if (u instanceof JSONArray) {
                        for (int j = 0; j < ((JSONArray) u).length(); j++) {
                            urls.add(((JSONArray) u).getString(j));
                        }
                    } else if (u instanceof String) {
                        urls.add((String) u);
                    }
                    PeerConnection.IceServer.Builder b = PeerConnection.IceServer.builder(urls);
                    if (s.has("username")) {
                        b.setUsername(s.getString("username"));
                    }
                    if (s.has("credential")) {
                        b.setPassword(s.getString("credential"));
                    }
                    out.add(b.createIceServer());
                }
                Log.i(TAG, "ICE extra: " + (out.size() - 1) + " servidores");
            }
        } catch (Exception e) {
            Log.w(TAG, "config/ice: " + e.getMessage());
        }
        return out;
    }

    // ---------------------------------------------------------- ICE listener

    private void startIceListener(final Signaling sig) {
        stopIceListener();
        final RtcSession expected = session;
        final RtdbClient.Sse sse = new RtdbClient.Sse();
        iceSse = sse;
        iceThread = new Thread(new Runnable() {
            @Override
            public void run() {
                // Garante que esta thread só serve a sessão atual — uma
                // sessão nova troca `session` e o loop morre aqui
                while (running && expected != null && session == expected) {
                    try {
                        rtdb.listen("cars/" + carId + "/calls/" + sig.callId() + "/ice/phone",
                                new RtdbClient.SseListener() {
                                    @Override
                                    public void onEvent(String event, String path, String data) {
                                        onRemoteIce(path, data);
                                    }

                                    @Override
                                    public void onError(Exception e) {
                                        Log.w(TAG, "ice SSE: " + e.getMessage());
                                    }
                                }, sse);
                    } catch (Exception e) {
                        if (!running || expected == null || session != expected) {
                            return;
                        }
                        try {
                            Thread.sleep(3_000);
                        } catch (InterruptedException ie) {
                            return;
                        }
                    }
                }
            }
        }, "SentinelICE");
        iceThread.start();
    }

    private void stopIceListener() {
        RtdbClient.Sse sse = iceSse;
        iceSse = null;
        if (sse != null) {
            sse.close();
        }
        Thread t = iceThread;
        iceThread = null;
        if (t != null) {
            t.interrupt();
        }
    }

    private void onRemoteIce(String path, String data) {
        try {
            if ("/".equals(path)) {
                // dump inicial: objeto {pushId: {candidate,...}}
                JSONObject all = new JSONObject(data);
                Iterator<String> keys = all.keys();
                while (keys.hasNext()) {
                    parseAndAdd(all.getJSONObject(keys.next()));
                }
            } else {
                parseAndAdd(new JSONObject(data));
            }
        } catch (Exception e) {
            Log.w(TAG, "onRemoteIce: " + e.getMessage());
        }
    }

    private void parseAndAdd(JSONObject o) {
        try {
            IceCandidate c = new IceCandidate(
                    o.optString("sdpMid", ""),
                    o.optInt("sdpMLineIndex", 0),
                    o.getString("candidate"));
            RtcSession s = session;
            if (s != null) {
                s.addRemoteIce(c);
            }
        } catch (Exception e) {
            Log.w(TAG, "bad ice: " + o);
        }
    }
}
