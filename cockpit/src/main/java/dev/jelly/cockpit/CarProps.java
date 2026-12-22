package dev.jelly.cockpit;

import android.content.Context;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * Acesso reflexivo ao CarPropertyManager (APIs ocultas do android.car).
 * Versão enxuta da classe do dashcam — só leituras. IDs confirmados na
 * unidade IHU629G; o mapa completo sai de `dumpsys car_service`
 * (ver docs/vhal.md).
 */
public final class CarProps {
    private static final String TAG = "CarProps";

    // IDs VHAL confirmados no carro (IHU629G)
    public static final int PERF_VEHICLE_SPEED = 291504647;         // float, km/h real
    public static final int PERF_VEHICLE_SPEED_DISPLAY = 291504648; // int, bruto painel (raw/18)
    public static final int CURRENT_GEAR = 289408001;               // int bitmask 1=N,2=R,4=P,8=D
    public static final int GEAR_SELECTION = 557875215;             // 0x2140800f, fallback da marcha
    public static final int PERF_ODOMETER = 291504644;              // float, km

    // Candidatos AOSP comuns — semântica pendente de validação no carro;
    // se a leitura vier null o painel mostra "—".
    public static final int RANGE_REMAINING = 291505160;            // 0x11600408 float, m
    public static final int EV_BATTERY_LEVEL = 291506441;           // 0x11600909 float, Wh
    public static final int FUEL_LEVEL = 291504903;                 // 0x11600307 int, ml

    private static Object car;
    private static Object propMgr;
    private static Method mGetProperty;
    private static Method mGetValue;
    private static Context appCtx;
    private static long lastConnectTry;
    private static boolean connecting;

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
                    // "already connected or connecting" é benigna
                    Log.d(TAG, "connect(): " + t.getCause());
                }
            }
            // getCarManager pode falhar enquanto conecta — retry até 5s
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
            Class<?> propMgrClass = propMgr.getClass();
            mGetProperty = propMgrClass.getMethod("getProperty", int.class, int.class);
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

    /**
     * connect() bloqueia até ~5s — nunca na UI thread. Esta variante
     * dispara a conexão numa thread e retorna; uma só vez por vez.
     */
    public static synchronized void connectAsync(final Context ctx) {
        if (propMgr != null || connecting) {
            return;
        }
        if (ctx != null) {
            appCtx = ctx.getApplicationContext();
        }
        if (appCtx == null) {
            return;
        }
        connecting = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                connect(appCtx);
                synchronized (CarProps.class) {
                    connecting = false;
                }
            }
        }, "carprops-connect").start();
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
    }

    /**
     * Retorna o valor cru da propriedade ou null se indisponível.
     * Nunca bloqueia: se ainda não conectou, dispara connectAsync e
     * retorna null nesta leitura.
     */
    public static synchronized Object raw(int propId) {
        if (propMgr == null) {
            // Retry lazy: o Car service pode ainda não estar pronto —
            // retenta a cada ~2s em vez de ficar mudo a sessão inteira
            if (appCtx != null
                    && System.currentTimeMillis() - lastConnectTry > 2_000) {
                connectAsync(appCtx);
            }
            return null;
        }
        try {
            Object cpv = mGetProperty.invoke(propMgr, propId, 0);
            return cpv == null ? null : mGetValue.invoke(cpv);
        } catch (Throwable t) {
            return null;
        }
    }

    public static float getFloat(int propId, float fallback) {
        Object v = raw(propId);
        if (v instanceof Number) {
            return ((Number) v).floatValue();
        }
        return fallback;
    }

    public static int getInt(int propId, int fallback) {
        Object v = raw(propId);
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        if (v instanceof int[]) {
            int[] arr = (int[]) v;
            return arr.length > 0 ? arr[0] : fallback;
        }
        return fallback;
    }

    /** Velocidade em km/h real; fallback no bruto do painel (raw/18). */
    public static float speedKmh() {
        float spd = getFloat(PERF_VEHICLE_SPEED, Float.NaN);
        if (!Float.isNaN(spd)) {
            return spd;
        }
        int raw = getInt(PERF_VEHICLE_SPEED_DISPLAY, -1);
        return raw >= 0 ? raw / 18.0f : Float.NaN;
    }

    /** Marcha decodificada do bitmask (1=N, 2=R, 4=P, 8=D, >=16=D1..D9). */
    public static String gearText() {
        int g = getInt(CURRENT_GEAR, 0);
        if (g == 0) {
            g = getInt(GEAR_SELECTION, 0);
        }
        switch (g & 0xF) {
            case 1: return "N";
            case 2: return "R";
            case 4: return "P";
            case 8: return "D";
            default: break;
        }
        if ((g & ~0xF) != 0) {
            return "D"; // marchas numeradas D1..D9 moram nos bits altos
        }
        return "—";
    }
}
