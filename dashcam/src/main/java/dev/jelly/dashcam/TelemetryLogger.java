package dev.jelly.dashcam;

import android.content.Context;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.Settings;
import android.util.Log;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Logger de telemetria 1 Hz: velocidade/marcha/ignição/seta via VHAL (só
 * leitura) + GPS do provider "gps". Escreve um .jsonl sidecar por clip:
 *   {"t":<ms do clip>,"wall":<epoch ms>,"kmh":..,"gear":"D","ign":..,"turn":..,
 *    "ind":<bitmask PANEL_* do painel>,"odo":..,"lat":..,"lon":..,"acc":..}
 * Também expõe snapshot() para o banner da UI.
 */
public final class TelemetryLogger {
    private static final String TAG = "TelemetryLogger";
    private static final long PERIOD_MS = 1_000;
    private static final long FIX_STALE_MS = 60_000;

    private final Context ctx;
    private final HandlerThread thread = new HandlerThread("TelemetryLogger");
    private Handler handler;
    private LocationManager lm;
    private volatile Location lastFix;
    private BufferedWriter writer;
    private File file;
    private long clipStartWallMs;
    private boolean running;

    // Último sample para o banner da UI
    private volatile float lastKmh = Float.NaN;
    private volatile String lastGear = "?";
    private volatile int lastIgn = -1;
    private volatile float lastOdo = Float.NaN;
    private volatile long lastSampleWall;
    private String lastIndraw = "";

    private final LocationListener listener = new LocationListener() {
        @Override
        public void onLocationChanged(Location loc) {
            lastFix = loc;
        }
        @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
        @Override public void onProviderEnabled(String provider) { }
        @Override public void onProviderDisabled(String provider) { }
    };

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            writeSample();
            handler.postDelayed(this, PERIOD_MS);
        }
    };

    public TelemetryLogger(Context ctx) {
        this.ctx = ctx;
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        thread.start();
        handler = new Handler(thread.getLooper());
        tryEnableLocationMode();
        try {
            lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000, 0f, listener,
                    thread.getLooper());
        } catch (Throwable t) {
            Log.w(TAG, "gps requestLocationUpdates: " + t.getMessage());
        }
        handler.post(tick);
    }

    public synchronized void stop() {
        running = false;
        closeWriter();
        if (lm != null) {
            try {
                lm.removeUpdates(listener);
            } catch (Throwable t) {
                Log.w(TAG, "removeUpdates: " + t.getMessage());
            }
        }
        thread.quitSafely();
    }

    /** Abre o sidecar de um novo clip. */
    public synchronized void newClip(File clipFile) {
        closeWriter();
        file = ClipStore.telemetryFor(clipFile);
        clipStartWallMs = System.currentTimeMillis();
        try {
            writer = new BufferedWriter(new FileWriter(file, true));
        } catch (IOException e) {
            Log.e(TAG, "open sidecar failed", e);
            writer = null;
        }
    }

    /** Duas linhas para o overlay queimado no vídeo. */
    public String[] overlayLines() {
        String time = new SimpleDateFormat("HH:mm:ss dd/MM", Locale.US).format(new Date());
        StringBuilder l1 = new StringBuilder(64).append(time);
        if (!Float.isNaN(lastKmh)) {
            l1.append(String.format(Locale.US, "  %.1f km/h", lastKmh));
        }
        l1.append("  ").append(lastGear);
        if (!Float.isNaN(lastOdo)) {
            l1.append(String.format(Locale.US, "  %,.0f km", lastOdo));
        }
        String l2;
        Location loc = lastFix;
        if (loc != null) {
            l2 = String.format(Locale.US, "%.5f, %.5f", loc.getLatitude(), loc.getLongitude());
            if (loc.hasAccuracy()) {
                l2 += String.format(Locale.US, " (±%.0fm)", loc.getAccuracy());
            }
            long ageS = (System.currentTimeMillis() - loc.getTime()) / 1000;
            if (ageS > FIX_STALE_MS / 1000) {
                l2 += " [fix " + ageS + "s]";
            }
        } else {
            l2 = "GPS --";
        }
        return new String[]{l1.toString(), l2};
    }

    /** Linha amigável para o banner da UI. */
    public String snapshot() {
        StringBuilder sb = new StringBuilder(96);
        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        sb.append(time);
        if (!Float.isNaN(lastKmh)) {
            sb.append(String.format(Locale.US, "   %.1f km/h", lastKmh));
        }
        sb.append("   ").append(lastGear);
        if (lastIgn >= 0) {
            sb.append("   ign:").append(lastIgn);
        }
        if (!Float.isNaN(lastOdo)) {
            sb.append(String.format(Locale.US, "   %,.0f km", lastOdo));
        }
        Location loc = lastFix;
        if (loc != null) {
            long ageS = (System.currentTimeMillis() - loc.getTime()) / 1000;
            sb.append(String.format(Locale.US, "   %.5f,%.5f", loc.getLatitude(), loc.getLongitude()));
            if (loc.hasAccuracy()) {
                sb.append(String.format(Locale.US, " (±%.0fm)", loc.getAccuracy()));
            }
            if (ageS > FIX_STALE_MS / 1000) {
                sb.append(" fix velho ").append(ageS).append("s");
            }
        } else {
            sb.append("   GPS --");
        }
        return sb.toString();
    }

    public long lastSampleWall() {
        return lastSampleWall;
    }

    /** Liga o provider de localização (platform-signed -> WRITE_SECURE_SETTINGS). */
    private void tryEnableLocationMode() {
        try {
            int mode = Settings.Secure.getInt(ctx.getContentResolver(), "location_mode", 0);
            if (mode == 0) {
                boolean ok = Settings.Secure.putInt(ctx.getContentResolver(), "location_mode", 3);
                Log.i(TAG, "location_mode 0->3: " + ok);
            }
        } catch (Throwable t) {
            Log.w(TAG, "enable location_mode: " + t.getMessage());
        }
    }

    private synchronized void writeSample() {
        long now = System.currentTimeMillis();
        lastKmh = CarProps.speedKmh();
        lastGear = CarProps.gearString();
        lastIgn = CarProps.getInt(CarProps.IGNITION_STATE, -1);
        int turn = CarProps.getInt(CarProps.TURN_LEVER, -1);
        lastOdo = CarProps.getFloat(CarProps.PERF_ODOMETER, Float.NaN);
        int ind = CarProps.peekPanel();
        String indraw = CarProps.panelRawDump();
        lastSampleWall = now;
        BufferedWriter w = writer;
        if (w == null) {
            return;
        }
        StringBuilder sb = new StringBuilder(160);
        sb.append("{\"t\":").append(now - clipStartWallMs)
          .append(",\"wall\":").append(now);
        if (!Float.isNaN(lastKmh)) {
            sb.append(String.format(Locale.US, ",\"kmh\":%.1f", lastKmh));
        }
        sb.append(CarProps.speedRawFields());
        sb.append(",\"gear\":\"").append(lastGear).append('"');
        if (lastIgn >= 0) sb.append(",\"ign\":").append(lastIgn);
        if (turn >= 0) sb.append(",\"turn\":").append(turn);
        if (ind != 0) sb.append(",\"ind\":").append(ind);
        // calibração: valores crus das props do painel quando mudam
        if (!indraw.equals(lastIndraw)) {
            lastIndraw = indraw;
            sb.append(",\"indraw\":\"").append(indraw.replace("\"", "'")).append('"');
        }
        if (!Float.isNaN(lastOdo)) sb.append(String.format(Locale.US, ",\"odo\":%.1f", lastOdo));
        Location loc = lastFix;
        if (loc != null) {
            sb.append(String.format(Locale.US, ",\"lat\":%.6f,\"lon\":%.6f",
                    loc.getLatitude(), loc.getLongitude()));
            if (loc.hasAccuracy()) {
                sb.append(String.format(Locale.US, ",\"acc\":%.1f", loc.getAccuracy()));
            }
            if (loc.hasSpeed()) {
                sb.append(String.format(Locale.US, ",\"gps_kmh\":%.1f", loc.getSpeed() * 3.6f));
            }
            if (loc.hasAltitude()) {
                sb.append(String.format(Locale.US, ",\"alt\":%.1f", loc.getAltitude()));
            }
            long ageS = (now - loc.getTime()) / 1000;
            if (ageS > FIX_STALE_MS / 1000) {
                sb.append(",\"fix_age_s\":").append(ageS);
            }
        }
        sb.append("}\n");
        try {
            w.write(sb.toString());
            w.flush();
        } catch (IOException e) {
            Log.w(TAG, "write: " + e.getMessage());
        }
    }

    private void closeWriter() {
        if (writer != null) {
            try {
                writer.close();
            } catch (IOException e) {
                Log.w(TAG, "close: " + e.getMessage());
            }
            writer = null;
        }
    }
}
