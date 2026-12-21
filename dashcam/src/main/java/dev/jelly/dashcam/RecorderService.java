package dev.jelly.dashcam;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.util.Log;
import android.view.Surface;

import dev.jelly.dashcam.sentinel.SentinelAgent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Serviço foreground que orquestra a gravação contínua:
 *   GlPipeline (mosaico EVS -> GL) -> Encoder (H.264 -> MP4 3 min)
 *   + TelemetryLogger (sidecar .jsonl) + rotação de clips por cap de storage.
 *
 * Iniciado pelo BootReceiver (BOOT_COMPLETED) ou pela MainActivity.
 * Como platform-signed (android.uid.system) + persistent=true, o sistema
 * reinicia o app se ele morrer.
 */
public final class RecorderService extends Service {
    private static final String TAG = "RecorderService";

    public static final String ACTION_START = "dev.jelly.dashcam.START";
    public static final String ACTION_STOP = "dev.jelly.dashcam.STOP";
    public static final String ACTION_RECOVER = "dev.jelly.dashcam.RECOVER";
    public static final String ACTION_STATUS = "dev.jelly.dashcam.STATUS";
    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_DETAIL = "detail";

    private static final int NOTIF_ID = 42;
    private static final String CHANNEL_ID = "rec";

    private static final float CAP_MIN_GB = 1f;
    private static final float CAP_MAX_GB = 500f;
    private static final float SEGMENT_MIN_MIN = 0.5f;
    private static final float SEGMENT_MAX_MIN = 30f;
    private static final long CLIP_MIN_MS = 5_000; // não gera clip se parar antes disso

    private static RecorderService instance;

    private final GlPipeline pipeline = new GlPipeline();
    private SentinelAgent sentinel;
    private TelemetryLogger telemetry;
    private IncidentWatch incidentWatch;
    /** Pós-locks agendados — a fila morre no stop, o pending em prefs cobre. */
    private ScheduledExecutorService incidentScheduler;
    private SharedPreferences prefs;
    private Thread worker;
    private int workerGen;
    private volatile boolean recording;
    private volatile String lastClipName = "-";
    private volatile long framesEncoded;
    private volatile long clipsTotalBytes;

    public static RecorderService getInstance() {
        return instance;
    }

    public GlPipeline pipeline() {
        return pipeline;
    }

    /** carId do sentinela para pareamento no celular (null se agente parado). */
    public String sentinelCarId() {
        SentinelAgent s = sentinel;
        return s != null ? s.carId() : null;
    }

    public boolean isRecording() {
        return recording;
    }

    /** Linha de telemetria atual para o banner (null se serviço sem telemetria). */
    public String telemetrySnapshot() {
        TelemetryLogger t = telemetry;
        return t != null ? t.snapshot() : null;
    }

    public String statusLine() {
        long locked = ClipStore.lockedBytes();
        return (recording ? "GRAVANDO " + lastClipName : "parado")
                + " | clips: " + (clipsTotalBytes / (1024 * 1024)) + " MB"
                + (locked > 0
                        ? " | travados: " + (locked / (1024 * 1024)) + " MB" : "")
                + " | frames: " + framesEncoded;
    }

    /**
     * Trava todos os clips que tocam a janela dos últimos `min` minutos
     * (o clip em gravação entra — mtime ≈ agora). Retorna quantos travou.
     */
    public int lockLastMinutes(int min) {
        int n = ClipStore.lockLastMinutes(min).size();
        clipsChanged();
        broadcastStatus(n + " clip(s) travados (últimos " + min + " min)");
        return n;
    }

    /** Trava/destrava um clip pelo basename sem ".mp4" (chave RTDB). */
    public boolean setClipLocked(String base, boolean locked) {
        boolean ok = ClipStore.setLocked(base, locked);
        if (ok) {
            clipsChanged();
            broadcastStatus((locked ? "travado " : "destravado ") + base);
        }
        return ok;
    }

    /** Re-conta o total e pede re-sync do índice RTDB (roda no worker). */
    private void clipsChanged() {
        clipsTotalBytes = ClipStore.totalBytes();
        SentinelAgent sa = sentinel;
        if (sa != null) {
            sa.notifyClipsChanged();
        }
    }

    /** Trava os clips que tocam [startMs, endMs]. Retorna quantos travou. */
    public int lockWindow(long startMs, long endMs) {
        int n = ClipStore.lockWindow(startMs, endMs).size();
        clipsChanged();
        return n;
    }

    // -------------------------------------------------------- incidentes

    /**
     * Chamado pelo IncidentWatch: trava [T-pre, agora] já, agenda a trava da
     * janela completa [T-pre, T+post] para quando o pós existir em disco, e
     * publica o incidente no RTDB. O pending em prefs cobre um restart que
     * aconteça antes do post-lock.
     */
    void onIncident(String reason) {
        long now = System.currentTimeMillis();
        long preMs = prefs.getInt("autolock_pre_s", 120) * 1000L;
        long postMs = prefs.getInt("autolock_post_s", 120) * 1000L;
        long winStart = now - preMs;
        long winEnd = now + postMs;
        addPendingIncident(now, reason);
        int n = lockWindow(winStart, now);
        Log.i(TAG, "incidente " + reason + ": " + n + " clip(s) travados já");
        broadcastStatus("incidente " + reason + ": " + n + " clip(s) travados");
        SentinelAgent sa = sentinel;
        if (sa != null) {
            sa.publishIncident(reason, now);
        }
        schedulePostLock(winStart, winEnd, now, reason);
    }

    private void schedulePostLock(final long winStart, final long winEnd,
            final long ts, final String reason) {
        final long delay = Math.max(0, winEnd - System.currentTimeMillis());
        ScheduledExecutorService sched = incidentScheduler;
        if (sched == null) {
            return; // serviço parando — o pending em prefs resolve no restart
        }
        sched.schedule(new Runnable() {
            @Override
            public void run() {
                int n = lockWindow(winStart, winEnd);
                removePendingIncident(ts);
                broadcastStatus("janela do incidente " + reason
                        + " fechada: " + n + " clip(s) travados");
            }
        }, delay, TimeUnit.MILLISECONDS);
    }

    /** Incidentes cujo post-lock não rodou (restart) — resolve os vencidos. */
    private void drainPendingIncidents() {
        long now = System.currentTimeMillis();
        long preMs = prefs.getInt("autolock_pre_s", 120) * 1000L;
        long postMs = prefs.getInt("autolock_post_s", 120) * 1000L;
        try {
            JSONArray arr = new JSONArray(prefs.getString("pending_incidents", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                long ts = o.optLong("ts");
                String reason = o.optString("reason");
                if (ts <= 0) {
                    removePendingIncident(ts);
                } else if (ts + postMs <= now) {
                    int n = lockWindow(ts - preMs, ts + postMs);
                    removePendingIncident(ts);
                    Log.i(TAG, "incidente pendente resolvido: " + reason
                            + " (" + n + " clips)");
                } else {
                    schedulePostLock(ts - preMs, ts + postMs, ts, reason);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "drainPending: " + e.getMessage());
        }
    }

    private void addPendingIncident(long ts, String reason) {
        try {
            JSONArray arr = new JSONArray(prefs.getString("pending_incidents", "[]"));
            JSONObject o = new JSONObject();
            o.put("ts", ts);
            o.put("reason", reason);
            arr.put(o);
            prefs.edit().putString("pending_incidents", arr.toString()).apply();
        } catch (Exception e) {
            Log.w(TAG, "pending incident: " + e.getMessage());
        }
    }

    private void removePendingIncident(long ts) {
        try {
            JSONArray arr = new JSONArray(prefs.getString("pending_incidents", "[]"));
            JSONArray keep = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && o.optLong("ts") != ts) {
                    keep.put(o);
                }
            }
            prefs.edit().putString("pending_incidents", keep.toString()).apply();
        } catch (Exception e) {
            Log.w(TAG, "pending incident: " + e.getMessage());
        }
    }

    public void setPreviewSurface(Surface s) {
        if (s != null) {
            pipeline.addOutput(s);
        }
    }

    public void removePreviewSurface(Surface s) {
        if (s != null) {
            pipeline.removeOutput(s);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL_ID, "Gravação dashcam", NotificationManager.IMPORTANCE_LOW));
        startForeground(NOTIF_ID, buildNotification("iniciando"));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            stopRecording();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_RECOVER.equals(action)) {
            if (pipeline != null) {
                pipeline.recoverCamera("botão");
            }
            return START_STICKY;
        }
        startRecording();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopRecording();
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------ recording

    private synchronized void startRecording() {
        if (recording) {
            return;
        }
        recording = true;
        pipeline.setListener(new GlPipeline.Listener() {
            @Override
            public void onInputState(boolean attached) {
                broadcastStatus(attached ? "feed conectado" : "feed indisponível — retry");
            }
            @Override
            public void onFrame(long timestampNanos) { }
        });
        pipeline.start();
        sentinel = new SentinelAgent(this, pipeline);
        sentinel.start();
        prefs = getSharedPreferences("cfg", MODE_PRIVATE);
        incidentScheduler = Executors.newSingleThreadScheduledExecutor();
        incidentWatch = new IncidentWatch(prefs, new IncidentWatch.Listener() {
            @Override
            public void onIncident(String reason) {
                RecorderService.this.onIncident(reason);
            }
        });
        incidentWatch.start();
        drainPendingIncidents();
        // Init pesado (Car, GPS, encoder) vai para a worker — nada bloqueia
        // a main thread / onStartCommand
        final int gen = ++workerGen;
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                initAndClipLoop(gen);
            }
        }, "ClipLoop");
        worker.start();
        broadcastStatus("gravando");
    }

    private synchronized void stopRecording() {
        recording = false;
        workerGen++; // geração nova: um worker zumbi antigo não retoma o loop
        // Teardown pode levar ~13s (join + EGL stop + Car disconnect) —
        // sai da main thread para não congelar a UI nem dar ANR
        final Thread w = worker;
        final TelemetryLogger t = telemetry;
        final SentinelAgent sa = sentinel;
        final IncidentWatch iw = incidentWatch;
        final ScheduledExecutorService sched = incidentScheduler;
        worker = null;
        telemetry = null;
        sentinel = null;
        incidentWatch = null;
        incidentScheduler = null;
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (iw != null) {
                    iw.stop();
                }
                if (sched != null) {
                    sched.shutdownNow(); // post-locks vão para o pending em prefs
                }
                if (sa != null) {
                    sa.stop(); // teardown de EGL/WebRTC fora da main
                }
                if (w != null) {
                    w.interrupt();
                    try {
                        w.join(10_000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                pipeline.stop();
                if (t != null) {
                    t.stop();
                }
                CarProps.disconnect();
            }
        }, "DashcamShutdown").start();
        broadcastStatus("parado");
    }

    private void checkPermissions() {
        boolean storage = checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
        boolean loc = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        if (!storage) {
            broadcastStatus("sem WRITE_EXTERNAL_STORAGE — rode: adb shell pm grant "
                    + getPackageName() + " android.permission.WRITE_EXTERNAL_STORAGE");
        }
        if (!loc) {
            broadcastStatus("sem ACCESS_FINE_LOCATION — GPS pode ficar inativo");
        }
    }

    /** Init pesado + loop principal de clips (roda na worker thread). */
    private void initAndClipLoop(int gen) {
        checkPermissions();
        CarProps.connect(this);
        TelemetryLogger tl = new TelemetryLogger(this);
        telemetry = tl;
        tl.start();

        SharedPreferences prefs = getSharedPreferences("cfg", MODE_PRIVATE);
        float capGb = prefs.getFloat("cap_gb", 10f);
        if (!(capGb >= CAP_MIN_GB) || capGb > CAP_MAX_GB) {
            capGb = 10f;
        }
        float segMin = prefs.getFloat("segment_min", 3f);
        if (!(segMin >= SEGMENT_MIN_MIN) || segMin > SEGMENT_MAX_MIN) {
            segMin = 3f;
        }
        long capBytes = (long) (capGb * 1024 * 1024 * 1024);
        long segmentMs = (long) (segMin * 60_000);
        Log.i(TAG, "clipLoop: cap=" + capBytes + "B segment=" + segmentMs + "ms");

        while (recording && gen == workerGen) {
            File clip = ClipStore.newClip();
            Encoder enc;
            long clipStart = System.currentTimeMillis();
            try {
                enc = Encoder.start(clip);
                pipeline.addOutput(enc.getInputSurface());
                tl.newClip(clip);
                lastClipName = clip.getName();
            } catch (IOException e) {
                Log.e(TAG, "encoder start failed", e);
                // O ctor pode ter criado o .mp4 de 0 bytes — apaga o órfão
                //noinspection ResultOfMethodCallIgnored
                clip.delete();
                broadcastStatus("erro encoder: " + e.getMessage());
                sleep(5_000);
                continue;
            }

            // Grava o segmento (sai antes se pararem o serviço)
            long deadline = clipStart + segmentMs;
            long lastOverlay = 0;
            while (recording && gen == workerGen && System.currentTimeMillis() < deadline) {
                sleep(500);
                if (System.currentTimeMillis() - lastOverlay >= 1_000) {
                    String[] ol = tl.overlayLines();
                    pipeline.setOverlayText(ol[0], ol[1]);
                    lastOverlay = System.currentTimeMillis();
                }
            }

            pipeline.removeOutput(enc.getInputSurface());
            enc.stop();
            framesEncoded += enc.encodedFrames();

            boolean tooShort = System.currentTimeMillis() - clipStart < CLIP_MIN_MS;
            if ((tooShort || enc.encodedFrames() == 0) && !ClipStore.isLocked(clip)) {
                // Fragmento inútil (stop imediato ou feed morto): apaga —
                // menos se foi travado no meio da gravação
                //noinspection ResultOfMethodCallIgnored
                clip.delete();
                File side = ClipStore.telemetryFor(clip);
                //noinspection ResultOfMethodCallIgnored
                side.delete();
            } else {
                ClipStore.enforceCap(capBytes);
            }
            clipsChanged();
            broadcastStatus("clip " + clip.getName());
        }
        Log.i(TAG, "clipLoop fim");
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void broadcastStatus(String detail) {
        Intent i = new Intent(ACTION_STATUS);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_STATE, recording ? "rec" : "idle");
        i.putExtra(EXTRA_DETAIL, detail + " | " + statusLine());
        sendBroadcast(i);
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(NOTIF_ID, buildNotification(detail));
    }

    private Notification buildNotification(String detail) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle("Jelly Dashcam")
                .setContentText(detail)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }
}
