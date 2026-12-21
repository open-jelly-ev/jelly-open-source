package dev.jelly.dashcam;

import android.content.SharedPreferences;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * Vigia de props do VHAL a 1 Hz que dispara auto-lock de clips em incidentes.
 *
 * Três classes de sinais:
 *   AUTO-LOCK (pref "autolock_enabled", default on): borda 0/null→≠0 em
 *     ADAS_EMERGENCY_RECORD_REQ, ACU_CRASHOUTPUTSTS e
 *     DRIVE_RADAR_CRASH_OUTPUT_STATE — sinais de colisão/emergência do carro.
 *   OBSERVE COM FLAG (default off — precisa calibrar no carro real):
 *     "tranco" via ESP_LAT_LONG_ACCEL (ev_jolt_autolock + jolt_ms2) e
 *     "intrusão suspeita" via porta/capô/malas com carro travado
 *     (ev_intrusion_autolock).
 *   SÓ LOG: SRS checksum, BMSH_FIRE_ALARM, DVR_EMERGENCY_COMMAND, props
 *     antitheft/PEPS — semântica de valor desconhecida ou volátil demais
 *     para disparar trava sem validação.
 *
 * Toda transição de prop observada vira uma linha em events.jsonl no
 * ClipStore.baseDir() — é o canal de calibração: dispare o alarme, sacuda
 * o carro e veja quais props mudaram.
 *
 * Limitação: com a central dormindo nada é lido/gravado — auto-lock só
 * funciona com a central ligada.
 */
public final class IncidentWatch {
    private static final String TAG = "IncidentWatch";
    private static final long PERIOD_MS = 1_000;
    private static final long COOLDOWN_MS = 10 * 60_000;
    private static final long EVENTS_MAX_BYTES = 1024 * 1024;

    private static final int MODE_EDGE = 0;   // auto-lock na borda 0→≠0
    private static final int MODE_JOLT = 1;   // magnitude > jolt_ms2 (flag)
    private static final int MODE_DOOR = 2;   // abertura com carro travado (flag)
    private static final int MODE_LOCKST = 3; // estado de trava — só log + lido pela regra DOOR
    private static final int MODE_LOG = 4;    // só log

    private static final class Watch {
        final int prop;
        final String name;
        final int mode;

        Watch(int prop, String name, int mode) {
            this.prop = prop;
            this.name = name;
            this.mode = mode;
        }
    }

    private static final Watch[] WATCHED = {
            // auto-lock direto: sinais de colisão/emergência
            new Watch(CarProps.ADAS_EMERGENCY_RECORD_REQ, "adas_emergency_req", MODE_EDGE),
            new Watch(CarProps.ACU_CRASHOUTPUTSTS, "acu_crash_out", MODE_EDGE),
            new Watch(CarProps.DRIVE_RADAR_CRASH_OUTPUT_STATE, "radar_crash_out", MODE_EDGE),
            // tranco — flag ev_jolt_autolock
            new Watch(CarProps.ESP_LAT_LONG_ACCEL, "esp_lat_long_accel", MODE_JOLT),
            // intrusão — flag ev_intrusion_autolock
            new Watch(CarProps.BCM_HOOD_STATUS, "hood_status", MODE_DOOR),
            new Watch(CarProps.BODY_DOOR_TRUNK_DOOR_POS, "trunk_pos", MODE_DOOR),
            new Watch(CarProps.DOOR_MOVE, "door_move", MODE_DOOR),
            // estado de trava (referência da regra de intrusão) — só log
            new Watch(CarProps.BODY_DOOR_LOCK_STATE, "door_lock_state", MODE_LOCKST),
            new Watch(CarProps.BODY_DOOR_UNLOCK_STATE, "door_unlock_state", MODE_LOCKST),
            new Watch(CarProps.TBOX_ALL_DOOR_LOCK, "tbox_all_door_lock", MODE_LOCKST),
            // painel de instrumentos — calibração de semântica das props
            // (a lâmpada de seta pisca de verdade? repouso do pedal de freio?)
            new Watch(CarProps.BODY_TURN_LEFT_SIGNAL_STATE, "turn_lamp_l", MODE_LOG),
            new Watch(CarProps.BODY_TURN_RIGHT_SIGNAL_STATE, "turn_lamp_r", MODE_LOG),
            new Watch(CarProps.TURN_SIGNAL_STATE, "turn_signal_state", MODE_LOG),
            new Watch(CarProps.HAZARD_LIGHTS_STATE, "hazard_state", MODE_LOG),
            new Watch(CarProps.HIGH_BEAM_LIGHTS_SWITCH, "high_beam_switch", MODE_LOG),
            new Watch(CarProps.REVERSE_SIGNAL, "reverse_signal", MODE_LOG),
            new Watch(CarProps.BRAKE_PEDAL_POSITION, "brake_pedal_pos", MODE_LOG),
            new Watch(CarProps.VCU_STS_BRK_SWITCH1, "brk_switch", MODE_LOG),
            new Watch(CarProps.MMI_ESC_BRAKE_PEDAL, "esc_brake_pedal", MODE_LOG),
            new Watch(CarProps.PARKING_BRAKE_ON, "parking_brake", MODE_LOG),
            new Watch(CarProps.IPKWARN_EPB_LIGHT, "epb_light", MODE_LOG),
            new Watch(CarProps.ESC_EPB_STS, "epb_sts", MODE_LOG),
            new Watch(CarProps.AUTO_HOLD_SWITCH_STATUS, "autohold_sw", MODE_LOG),
            new Watch(CarProps.DRIVE_AUTO_HOLD, "autohold", MODE_LOG),
            new Watch(CarProps.AUTO_HOLD_OPERATION_REQUEST, "autohold_req", MODE_LOG),
            new Watch(CarProps.MCU_HOLD_ON_NETWORK, "mcu_hold", MODE_LOG),
            new Watch(CarProps.ESC_HBB_STS, "hbb_sts", MODE_LOG),
            new Watch(CarProps.ESC_CDP_ACTIVE, "cdp_active", MODE_LOG),
            new Watch(CarProps.IPKWARN_PARK, "ipk_park", MODE_LOG),
            new Watch(CarProps.ESC_MCYLINDER_PRESSURE, "mcyl_press", MODE_LOG),
            // semântica desconhecida — só log
            new Watch(CarProps.SRS_CRASH_OUTPUT_STATUS_CHECK_SUM, "srs_crash_checksum", MODE_LOG),
            new Watch(CarProps.BMSH_FIRE_ALARM, "bmsh_fire_alarm", MODE_LOG),
            new Watch(CarProps.DVR_EMERGENCY_COMMAND, "dvr_emergency_cmd", MODE_LOG),
            new Watch(CarProps.VCU_ANTITHEFT_SET_RESP, "vcu_antitheft", MODE_LOG),
            new Watch(CarProps.IPU_ANTITHEFT_SET_RESP, "ipu_antitheft", MODE_LOG),
            new Watch(CarProps.PEPS_WARNING_STOP_EMERGENCY, "peps_warn_stop_emg", MODE_LOG),
    };

    public interface Listener {
        void onIncident(String reason);
    }

    private final SharedPreferences prefs;
    private final Listener listener;
    private final HandlerThread thread = new HandlerThread("IncidentWatch");
    private final Map<Integer, Object> lastValues = new HashMap<Integer, Object>();
    private final Map<String, Long> lastFire = new HashMap<String, Long>();
    private Handler handler;
    private volatile boolean running;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            poll();
            handler.postDelayed(this, PERIOD_MS);
        }
    };

    public IncidentWatch(SharedPreferences prefs, Listener listener) {
        this.prefs = prefs;
        this.listener = listener;
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(tick);
        Log.i(TAG, "watch start");
    }

    public synchronized void stop() {
        running = false;
        thread.quitSafely();
    }

    // ------------------------------------------------------------ polling

    private void poll() {
        boolean autolock = prefs.getBoolean("autolock_enabled", true);
        boolean joltOn = autolock && prefs.getBoolean("ev_jolt_autolock", false);
        boolean intrOn = autolock && prefs.getBoolean("ev_intrusion_autolock", false);
        float joltThr = prefs.getFloat("jolt_ms2", 8f);
        for (Watch w : WATCHED) {
            Object raw;
            try {
                raw = CarProps.raw(w.prop);
            } catch (Throwable t) {
                continue;
            }
            Object prev = lastValues.put(w.prop, raw);
            // Baseline: primeiro valor visto de cada prop nunca dispara —
            // um estado já presente no boot não é evento.
            if (prev == null || valuesEqual(prev, raw)) {
                continue;
            }
            logEvent(w.name, raw);
            switch (w.mode) {
                case MODE_EDGE:
                    if (autolock && isZeroish(prev) && !isZeroish(raw)) {
                        fire(w.name, w.name);
                    }
                    break;
                case MODE_JOLT:
                    if (joltOn) {
                        double mag = magnitude(raw);
                        if (!Double.isNaN(mag) && mag >= joltThr) {
                            fire("tranco", "tranco " + String.format(
                                    java.util.Locale.US, "%.1f", mag));
                        }
                    }
                    break;
                case MODE_DOOR:
                    if (intrOn && isCarLocked()) {
                        fire("intrusão " + w.name, "intrusão " + w.name);
                    }
                    break;
                default:
                    break; // LOCKST e LOG: só o logEvent acima
            }
        }
    }

    /** Carro aparenta travado se alguma prop de trava lê ≠0. */
    private boolean isCarLocked() {
        return CarProps.getInt(CarProps.BODY_DOOR_LOCK_STATE, 0) != 0
                || CarProps.getInt(CarProps.TBOX_ALL_DOOR_LOCK, 0) != 0;
    }

    /** Cooldown por fonte — a razão (com magnitude) não pode dar bypass. */
    private void fire(String key, String reason) {
        long now = System.currentTimeMillis();
        Long last = lastFire.get(key);
        if (last != null && now - last < COOLDOWN_MS) {
            return;
        }
        lastFire.put(key, now);
        Log.i(TAG, "incidente: " + reason);
        listener.onIncident(reason);
    }

    // ------------------------------------------------------------ helpers

    /** Considera "zero" null, 0 numérico, array todo-zero ou "0". */
    private static boolean isZeroish(Object v) {
        if (v == null) {
            return true;
        }
        if (v instanceof Number) {
            return ((Number) v).doubleValue() == 0;
        }
        if (v instanceof int[]) {
            for (int x : (int[]) v) {
                if (x != 0) {
                    return false;
                }
            }
            return true;
        }
        if (v instanceof float[]) {
            for (float x : (float[]) v) {
                if (x != 0) {
                    return false;
                }
            }
            return true;
        }
        if (v instanceof String) {
            String s = ((String) v).trim();
            return s.isEmpty() || "0".equals(s);
        }
        return false;
    }

    private static boolean valuesEqual(Object a, Object b) {
        if (a == null || b == null) {
            return a == b;
        }
        if (a instanceof int[] && b instanceof int[]) {
            return java.util.Arrays.equals((int[]) a, (int[]) b);
        }
        if (a instanceof float[] && b instanceof float[]) {
            return java.util.Arrays.equals((float[]) a, (float[]) b);
        }
        return a.equals(b);
    }

    /** Maior |componente| do valor (Number, array numérico ou string). */
    private static double magnitude(Object v) {
        if (v instanceof Number) {
            return Math.abs(((Number) v).doubleValue());
        }
        if (v instanceof int[]) {
            double m = 0;
            for (int x : (int[]) v) {
                m = Math.max(m, Math.abs(x));
            }
            return m;
        }
        if (v instanceof float[]) {
            double m = 0;
            for (float x : (float[]) v) {
                m = Math.max(m, Math.abs(x));
            }
            return m;
        }
        if (v instanceof String) {
            try {
                double m = 0;
                for (String p : ((String) v).split("[ ,;\\[\\]]+")) {
                    if (!p.isEmpty()) {
                        m = Math.max(m, Math.abs(Double.parseDouble(p)));
                    }
                }
                return m;
            } catch (NumberFormatException e) {
                return Double.NaN;
            }
        }
        return Double.NaN;
    }

    private static String jsonVal(Object v) {
        if (v == null) {
            return "null";
        }
        if (v instanceof Number) {
            return v.toString();
        }
        if (v instanceof int[] || v instanceof float[]) {
            StringBuilder sb = new StringBuilder("[");
            int n = v instanceof int[] ? ((int[]) v).length : ((float[]) v).length;
            for (int i = 0; i < n; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(v instanceof int[] ? ((int[]) v)[i] : ((float[]) v)[i]);
            }
            return sb.append(']').toString();
        }
        return '"' + String.valueOf(v).replace("\"", "'") + '"';
    }

    /** Linha {"wall","prop","v"} em events.jsonl — canal de calibração. */
    private void logEvent(String prop, Object raw) {
        File f = new File(ClipStore.baseDir(), "events.jsonl");
        if (f.length() > EVENTS_MAX_BYTES) {
            File old = new File(ClipStore.baseDir(), "events.jsonl.1");
            //noinspection ResultOfMethodCallIgnored
            old.delete();
            //noinspection ResultOfMethodCallIgnored
            f.renameTo(old);
        }
        BufferedWriter w = null;
        try {
            w = new BufferedWriter(new FileWriter(f, true));
            w.write("{\"wall\":" + System.currentTimeMillis()
                    + ",\"prop\":\"" + prop + "\",\"v\":" + jsonVal(raw) + "}");
            w.newLine();
        } catch (IOException e) {
            Log.w(TAG, "events: " + e.getMessage());
        } finally {
            if (w != null) {
                try {
                    w.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
