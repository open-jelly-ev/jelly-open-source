package dev.jelly.cockpit;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Serviço foreground do dashboard: garante o freeform habilitado,
 * self-habilita o notification listener do painel de música e reaplica
 * os bounds das tasks hospedadas a cada ~2s (divisor arrastado, janela
 * movida pelo sistema ou task morta → relança).
 */
public final class CockpitService extends Service {
    private static final String TAG = "Cockpit";
    private static final String CHANNEL = "cockpit";
    private static final int NOTIF_ID = 1;

    /** A MainActivity informa os bounds desejados por pacote hospedado. */
    public interface HostedProvider {
        /** pkg -> rect de tela; null = não gerenciar agora. */
        Map<String, Rect> hostedBounds();
    }

    private static volatile HostedProvider provider;
    private static volatile CockpitService instance;

    public static void setProvider(HostedProvider p) {
        provider = p;
    }

    /** Acorda o loop para reaplicar bounds imediatamente. */
    public static void kick() {
        CockpitService s = instance;
        if (s != null) {
            s.handler.removeCallbacks(s.applyOnce);
            s.handler.post(s.applyOnce);
        }
    }

    public static Intent intent(Context ctx) {
        return new Intent(ctx, CockpitService.class);
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    // último rect aplicado por pacote — evita resize em loop se nada mudou
    private final Map<String, Rect> applied = new HashMap<String, Rect>();
    // próximo instante permitido de relançamento por pacote (backoff)
    private final Map<String, Long> launchBackoff = new HashMap<String, Long>();

    private final Runnable applyOnce = new Runnable() {
        @Override
        public void run() {
            try {
                FreeformTasks.ensureFreeform(CockpitService.this);
                applyHosted();
            } catch (Throwable t) {
                Log.w(TAG, "applyOnce: " + t);
            }
            handler.postDelayed(this, 2_000);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        NotificationManager nm =
                (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL, "Cockpit", NotificationManager.IMPORTANCE_MIN));
        }
        Notification n = new Notification.Builder(this, CHANNEL)
                .setContentTitle("Jelly Cockpit")
                .setContentText("gerenciando painéis")
                .setSmallIcon(R.drawable.ic_launcher)
                .build();
        startForeground(NOTIF_ID, n);
        FreeformTasks.ensureFreeform(this);
        ensureMediaListener(this);
        handler.post(applyOnce);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(applyOnce);
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------ hosted

    /** Lança/posiciona/remove tasks conforme o mapa desejado do provider. */
    private void applyHosted() {
        HostedProvider p = provider;
        if (p == null) {
            return;
        }
        Map<String, Rect> want = p.hostedBounds();
        if (want == null) {
            return;
        }
        for (Map.Entry<String, Rect> e : want.entrySet()) {
            String pkg = e.getKey();
            Rect r = e.getValue();
            int taskId = FreeformTasks.findTaskId(this, pkg);
            if (taskId < 0) {
                // rect antigo não vale para a task nova — relança e
                // reaplica bounds quando ela aparecer
                applied.remove(pkg);
                long now = System.currentTimeMillis();
                Long next = launchBackoff.get(pkg);
                if (next == null || now >= next) {
                    boolean ok = FreeformTasks.launchHosted(this, pkg);
                    launchBackoff.put(pkg, now + (ok ? 4_000 : 30_000));
                }
                continue;
            }
            Rect cur = applied.get(pkg);
            if (r.equals(cur)) {
                continue;
            }
            if (FreeformTasks.resizeTask(taskId, r)
                    || (FreeformTasks.moveToFreeform(taskId)
                            && FreeformTasks.resizeTask(taskId, r))) {
                applied.put(pkg, new Rect(r));
            }
        }
        // pacotes que saíram do layout → fecha a task hospedada
        Iterator<String> it = applied.keySet().iterator();
        while (it.hasNext()) {
            String pkg = it.next();
            if (!want.containsKey(pkg)) {
                int taskId = FreeformTasks.findTaskId(this, pkg);
                if (taskId >= 0) {
                    FreeformTasks.removeTask(taskId);
                }
                launchBackoff.remove(pkg);
                it.remove();
            }
        }
    }

    // ------------------------------------------------------------ mídia

    /**
     * Self-enable do notification listener via WRITE_SECURE_SETTINGS,
     * preservando entradas já habilitadas (separadas por ':').
     */
    public static void ensureMediaListener(Context ctx) {
        try {
            String flat = new ComponentName(ctx, MusicNotificationListener.class)
                    .flattenToString();
            String cur = Settings.Secure.getString(ctx.getContentResolver(),
                    "enabled_notification_listeners");
            if (cur != null) {
                for (String entry : cur.split(":")) {
                    if (entry.equals(flat)) {
                        return;
                    }
                }
            }
            String next = (cur == null || cur.isEmpty())
                    ? flat : cur + ":" + flat;
            Settings.Secure.putString(ctx.getContentResolver(),
                    "enabled_notification_listeners", next);
            Log.i(TAG, "notification listener habilitado: " + flat);
        } catch (Throwable t) {
            Log.w(TAG, "ensureMediaListener: " + t);
        }
    }
}
