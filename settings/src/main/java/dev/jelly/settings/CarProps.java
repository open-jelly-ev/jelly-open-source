package dev.jelly.settings;

import android.content.Context;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * Acesso reflexivo ao CarPropertyManager (APIs ocultas do android.car).
 * Leitura + escrita — fallback direto no VHAL quando o adaptapi não mapeia
 * a função para uma prop. IDs mapeados em docs/vhal.md.
 */
public final class CarProps {
    private static final String TAG = "CarProps";

    // Candidatos VHAL do volume/bip do sensor de ré (ver docs/vhal.md)
    public static final int PARKING_AUXILIARY_SWITCH = 557883729;  // 0x2140a151 destino do SETTING_FUNC_PDC_SWITCH
    public static final int PDC_UART_REQUEST = 557883777;          // 0x2140a181
    public static final int PDC_VOLUME_REQUEST = 557883778;        // 0x2140a182
    public static final int PCP_VOLUME_MUTE = 557883467;           // 0x2140904b
    public static final int PCP_VOLUME_STATUS = 557883468;         // 0x2140904c
    public static final int PCP_VOLUME_ADJUST = 557883469;         // 0x2140904d
    public static final int PCP_VOLUME_MUTE_SET = 557883470;       // 0x2140904e
    public static final int BODY_ALARM_VOLUME_SET = 557850798;     // 0x214020ae
    public static final int MCU_DSP_VOLUME_CTR = 557862182;        // 0x21404526
    public static final int AVAS_VOLUME = 557883721;               // 0x2140a149

    private static Object car;
    private static volatile Object propMgr;
    private static volatile Object audioMgr;
    private static volatile Method mGetProperty;
    private static volatile Method mGetValue;
    private static Context appCtx;
    private static long lastConnectTry;

    private CarProps() {
    }

    public static synchronized boolean connect(Context ctx) {
        if (propMgr != null) {
            return true;
        }
        if (ctx != null) {
            appCtx = ctx.getApplicationContext();
        }
        disconnect();
        lastConnectTry = System.currentTimeMillis();
        try {
            Class<?> carClass = Class.forName("android.car.Car");
            car = carClass.getMethod("createCar", Context.class).invoke(null, appCtx);
            Method isConnected = car.getClass().getMethod("isConnected");
            if (!Boolean.TRUE.equals(isConnected.invoke(car))) {
                try {
                    car.getClass().getMethod("connect").invoke(car);
                } catch (Throwable t) {
                    Log.d(TAG, "connect(): " + t.getCause());
                }
            }
            for (int i = 0; i < 50 && propMgr == null; i++) {
                try {
                    propMgr = car.getClass().getMethod("getCarManager", String.class)
                            .invoke(car, "property");
                } catch (Throwable t) {
                    Thread.sleep(100);
                }
            }
            if (propMgr == null) {
                throw new IllegalStateException("getCarManager(property) timeout");
            }
            mGetProperty = propMgr.getClass().getMethod("getProperty", int.class, int.class);
            Class<?> cpv = Class.forName("android.car.hardware.CarPropertyValue");
            mGetValue = cpv.getMethod("getValue");
            Log.i(TAG, "Car property manager conectado");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "connect failed", t);
            propMgr = null;
            return false;
        }
    }

    public static synchronized void disconnect() {
        if (car != null) {
            try {
                car.getClass().getMethod("disconnect").invoke(car);
            } catch (Throwable t) {
                Log.w(TAG, "disconnect: " + t.getMessage());
            }
        }
        car = null;
        propMgr = null;
        audioMgr = null;
    }

    public static boolean isConnected() {
        if (propMgr == null && appCtx != null
                && System.currentTimeMillis() - lastConnectTry > 2_000) {
            connect(appCtx);
        }
        return propMgr != null;
    }

    /** Valor cru da propriedade ou null se indisponível. */
    public static Object raw(int propId) {
        if (!isConnected()) {
            return null;
        }
        try {
            Object cpv = mGetProperty.invoke(propMgr, propId, 0);
            return cpv == null ? null : mGetValue.invoke(cpv);
        } catch (Throwable t) {
            return null;
        }
    }

    /** "ok" ou mensagem de erro. Tenta setIntProperty(int,int,int). */
    public static String setInt(int propId, int area, int value) {
        if (!isConnected()) {
            return "err: property manager não conectado";
        }
        try {
            propMgr.getClass()
                    .getMethod("setIntProperty", int.class, int.class, int.class)
                    .invoke(propMgr, propId, area, value);
            return "ok";
        } catch (NoSuchMethodException ns) {
            try {
                propMgr.getClass()
                        .getMethod("setIntProperty", int.class, int.class)
                        .invoke(propMgr, propId, value);
                return "ok";
            } catch (Throwable t2) {
                return "err: " + msg(t2);
            }
        } catch (Throwable t) {
            return "err: " + msg(t);
        }
    }

    private static Object audioManager() throws Throwable {
        if (!isConnected()) {
            throw new IllegalStateException("car não conectado");
        }
        if (audioMgr == null) {
            audioMgr = car.getClass().getMethod("getCarManager", String.class)
                    .invoke(car, "audio");
        }
        return audioMgr;
    }

    /**
     * Nível de alarme do veículo direto no CarAudioManager (extensão vendor
     * usada pelo SoundModule para PAS_FUNC_RCTA_WARNING_VOLUME). Aceita 0..3
     * — o adaptapi só expõe 1..3; 0 pode ser corte maior/mute.
     */
    public static String setVehicleAlarmLevel(int level) {
        try {
            Object m = audioManager();
            m.getClass().getMethod("setVehicleAlarmLevel", int.class)
                    .invoke(m, level);
            return "ok";
        } catch (Throwable t) {
            return "err: " + msg(t);
        }
    }

    public static Integer getVehicleAlarmLevel() {
        try {
            Object m = audioManager();
            Object v = m.getClass().getMethod("getVehicleAlarmLevel").invoke(m);
            return v instanceof Number ? ((Number) v).intValue() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    public static String fmt(Object v) {
        if (v == null) {
            return "-";
        }
        if (v instanceof int[]) {
            StringBuilder sb = new StringBuilder("[");
            for (int x : (int[]) v) {
                sb.append(sb.length() > 1 ? "," : "").append(x);
            }
            return sb.append(']').toString();
        }
        if (v instanceof float[]) {
            StringBuilder sb = new StringBuilder("[");
            for (float x : (float[]) v) {
                sb.append(sb.length() > 1 ? "," : "").append(x);
            }
            return sb.append(']').toString();
        }
        return String.valueOf(v);
    }

    private static String msg(Throwable t) {
        Throwable c = t.getCause() != null ? t.getCause() : t;
        String m = c.getMessage();
        return c.getClass().getSimpleName() + (m != null ? ": " + m : "");
    }
}
