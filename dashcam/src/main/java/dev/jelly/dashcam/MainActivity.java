package dev.jelly.dashcam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.util.List;
import java.util.Locale;

/**
 * UI: mosaico das câmeras em fullscreen + banner de telemetria (horário,
 * velocidade, marcha, GPS, odômetro) e status de gravação por cima.
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback {

    private TextView status;
    private TextView banner;
    private TextView lockWarn;
    private SurfaceView preview;
    private Surface previewSurface;
    private EditText capInput;
    private TextView sentinelId;
    private SharedPreferences prefs;
    private final Handler ticker = new Handler(Looper.getMainLooper());

    private final BroadcastReceiver statusRx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            refreshStatus();
        }
    };

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            // (re)anexa o preview quando o serviço sobe depois da surface
            RecorderService svc = RecorderService.getInstance();
            if (svc != null && previewSurface != null) {
                svc.setPreviewSurface(previewSurface);
            }
            refreshStatus();
            ticker.postDelayed(this, 1_000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("cfg", MODE_PRIVATE);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        preview = new SurfaceView(this);
        root.addView(preview, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        preview.getHolder().addCallback(this);

        // Banner de telemetria + aviso de clips travados (topo, sobre o vídeo)
        banner = new TextView(this);
        banner.setTextColor(Color.WHITE);
        banner.setTextSize(18f);
        banner.setPadding(24, 16, 24, 16);
        banner.setBackgroundColor(0xAA000000);
        lockWarn = new TextView(this);
        lockWarn.setTextColor(Color.WHITE);
        lockWarn.setTextSize(13f);
        lockWarn.setPadding(24, 4, 24, 8);
        lockWarn.setBackgroundColor(0xCCB26A00);
        lockWarn.setVisibility(View.GONE);
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.VERTICAL);
        topBar.addView(banner);
        topBar.addView(lockWarn);
        FrameLayout.LayoutParams bannerLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP);
        root.addView(topBar, bannerLp);

        // Status (rodapé)
        status = new TextView(this);
        status.setTextColor(0xFF9CCC65);
        status.setTextSize(13f);
        status.setPadding(24, 8, 24, 8);
        status.setBackgroundColor(0xAA000000);
        FrameLayout.LayoutParams statusLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        root.addView(status, statusLp);

        // Controles (lado direito, verticais)
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(16, 16, 16, 16);
        controls.setGravity(Gravity.CENTER);
        Button start = new Button(this);
        start.setText("Iniciar");
        start.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startService(); }
        });
        Button stop = new Button(this);
        stop.setText("Parar");
        stop.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { stopService(); }
        });
        Button recover = new Button(this);
        recover.setText("Destravar câmera");
        recover.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { recoverCamera(); }
        });
        capInput = new EditText(this);
        capInput.setHint("Cap GB");
        capInput.setText(String.valueOf(prefs.getFloat("cap_gb", 10f)));
        Button save = new Button(this);
        save.setText("Salvar cap");
        save.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { saveCfg(); }
        });
        controls.addView(start);
        controls.addView(stop);
        controls.addView(recover);

        // Trava de clips: janela relativa + histórico individual
        TextView lockLabel = new TextView(this);
        lockLabel.setText("Travar últimos:");
        lockLabel.setTextColor(Color.WHITE);
        lockLabel.setTextSize(13f);
        lockLabel.setPadding(8, 12, 8, 0);
        controls.addView(lockLabel);
        LinearLayout lockRow = new LinearLayout(this);
        lockRow.setOrientation(LinearLayout.HORIZONTAL);
        int[] mins = {1, 5, 15};
        for (int i = 0; i < mins.length; i++) {
            final int min = mins[i];
            Button b = new Button(this);
            b.setText(min + "min");
            b.setTextSize(12f);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { lockLast(min); }
            });
            lockRow.addView(b);
        }
        controls.addView(lockRow);
        Button clipsBtn = new Button(this);
        clipsBtn.setText("Clips");
        clipsBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showClipsDialog(); }
        });
        controls.addView(clipsBtn);
        final Button autolock = new Button(this);
        autolock.setText(autolockLabel());
        autolock.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean on = !prefs.getBoolean("autolock_enabled", true);
                prefs.edit().putBoolean("autolock_enabled", on).apply();
                autolock.setText(autolockLabel());
                status.setText("auto-trava " + (on ? "ligada" : "desligada"));
            }
        });
        controls.addView(autolock);

        controls.addView(capInput);
        controls.addView(save);
        // carId do sentinela — é o código de pareamento do app do celular
        sentinelId = new TextView(this);
        sentinelId.setTextColor(0xFF80DEEA);
        sentinelId.setTextSize(13f);
        sentinelId.setPadding(8, 12, 8, 4);
        controls.addView(sentinelId);
        FrameLayout.LayoutParams ctlLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
        root.addView(controls, ctlLp);

        setContentView(root);
        requestPermissions(new String[]{
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
                Manifest.permission.ACCESS_FINE_LOCATION}, 1);
        refreshStatus();
        startService(); // auto-inicia ao abrir a app também
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter(RecorderService.ACTION_STATUS);
        registerReceiver(statusRx, f);
        ticker.post(tick);
    }

    @Override
    protected void onPause() {
        unregisterReceiver(statusRx);
        ticker.removeCallbacks(tick);
        super.onPause();
    }

    private void startService() {
        Intent svc = new Intent(this, RecorderService.class);
        svc.setAction(RecorderService.ACTION_START);
        startForegroundService(svc);
    }

    private void stopService() {
        Intent svc = new Intent(this, RecorderService.class);
        svc.setAction(RecorderService.ACTION_STOP);
        startService(svc);
    }

    private void recoverCamera() {
        Intent svc = new Intent(this, RecorderService.class);
        svc.setAction(RecorderService.ACTION_RECOVER);
        startService(svc);
        status.setText("destravando câmera…");
    }

    /** Trava os clips que tocam a janela dos últimos `min` minutos. */
    private void lockLast(int min) {
        RecorderService svc = RecorderService.getInstance();
        if (svc == null) {
            status.setText("serviço parado");
            return;
        }
        int n = svc.lockLastMinutes(min);
        status.setText(n + " clip(s) travados (últimos " + min + " min)");
    }

    /** Histórico: lista todos os clips com toggle de trava por item. */
    private void showClipsDialog() {
        final List<File> clips = ClipStore.clipsSortedDesc();
        String[] items = new String[clips.size()];
        for (int i = 0; i < clips.size(); i++) {
            File f = clips.get(i);
            items[i] = f.getName() + "  (" + (f.length() / (1024 * 1024)) + " MB)"
                    + (ClipStore.isLocked(f) ? "  [TRAVADO]" : "");
        }
        new AlertDialog.Builder(this)
                .setTitle("Clips (" + clips.size() + ") — toque p/ travar/destravar")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        File f = clips.get(which);
                        String base = f.getName().replaceFirst("\\.mp4$", "");
                        RecorderService svc = RecorderService.getInstance();
                        if (svc != null) {
                            svc.setClipLocked(base, !ClipStore.isLocked(f));
                        } else {
                            ClipStore.setLocked(base, !ClipStore.isLocked(f));
                        }
                        d.dismiss();
                        showClipsDialog(); // reabre com a lista atualizada
                    }
                })
                .setNegativeButton("Fechar", null)
                .show();
    }

    private String autolockLabel() {
        return "Auto-trava: "
                + (prefs.getBoolean("autolock_enabled", true) ? "ON" : "OFF");
    }

    private void saveCfg() {
        try {
            float cap = Float.parseFloat(capInput.getText().toString());
            if (!(cap >= 1f) || cap > 500f) {
                status.setText("cap inválido (1..500 GB)");
                return;
            }
            prefs.edit().putFloat("cap_gb", cap).apply();
            status.setText("cap salvo: " + cap + " GB");
        } catch (NumberFormatException e) {
            status.setText("cap inválido");
        }
    }

    private void refreshStatus() {
        long locked = ClipStore.lockedBytes();
        float capGb = prefs.getFloat("cap_gb", 10f);
        long capBytes = (long) (capGb * 1024 * 1024 * 1024);
        if (locked > capBytes * 0.15f) {
            lockWarn.setText(String.format(Locale.US,
                    "AVISO: %.1f GB em clips travados (imunes à rotação)",
                    locked / (1024f * 1024f * 1024f)));
            lockWarn.setVisibility(View.VISIBLE);
        } else {
            lockWarn.setVisibility(View.GONE);
        }
        RecorderService svc = RecorderService.getInstance();
        if (svc == null) {
            status.setText("serviço parado");
            banner.setText("--");
            sentinelId.setText("Sentinela: --");
            return;
        }
        status.setText(svc.statusLine());
        String cid = svc.sentinelCarId();
        sentinelId.setText(cid != null ? "Sentinela: " + cid : "Sentinela: --");
        String snap = svc.telemetrySnapshot();
        banner.setText((svc.isRecording() ? "● REC   " : "") + (snap != null ? snap : "telemetria --"));
        banner.setTextColor(svc.isRecording() ? 0xFFFF5252 : Color.WHITE);
    }

    // ---------------------------------------------------------- preview

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        previewSurface = holder.getSurface();
        RecorderService svc = RecorderService.getInstance();
        if (svc != null) {
            svc.setPreviewSurface(previewSurface);
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) { }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        RecorderService svc = RecorderService.getInstance();
        if (svc != null && previewSurface != null) {
            svc.removePreviewSurface(previewSurface);
        }
        previewSurface = null;
    }
}
