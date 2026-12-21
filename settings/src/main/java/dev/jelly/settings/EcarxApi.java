package dev.jelly.settings;

import android.content.Context;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * Acesso reflexivo ao adaptapi ECARX (com.ecarx.xui.adaptapi.car.*).
 * Entry point: Car.create(ctx) -> connect() -> getICarFunction().
 * IDs/valores mapeados em docs/pdc-volume.md (AdapterAPIImpl.jar).
 */
public final class EcarxApi {
    private static final String TAG = "EcarxApi";

    private static Object car;
    private static volatile Object carFn;
    private static Context appCtx;
    private static long lastConnectTry;

    private EcarxApi() {
    }

    public static synchronized boolean connect(Context ctx) {
        if (carFn != null) {
            return true;
        }
        if (ctx != null) {
            appCtx = ctx.getApplicationContext();
        }
        disconnect();
        lastConnectTry = System.currentTimeMillis();
        try {
            car = Class.forName("com.ecarx.xui.adaptapi.car.Car")
                    .getMethod("create", Context.class).invoke(null, appCtx);
            if (car == null) {
                throw new IllegalStateException("Car.create retornou null");
            }
            // connect() existe no CarImpl mas não na interface ICar — async:
            // chamar métodos antes do binder subir falha ("do you connect the
            // car service??"). Poll isConnected() do singleton até 5s.
            try {
                car.getClass().getMethod("connect").invoke(car);
            } catch (Throwable t) {
                Log.d(TAG, "connect(): " + t.getCause());
            }
            try {
                Object sm = Class.forName(
                        "com.ecarx.xui.adaptapi.car.impl.vehicle.VehicleSignalManager")
                        .getMethod("getInstance", Context.class).invoke(null, appCtx);
                Method isConn = sm.getClass().getMethod("isConnected");
                for (int i = 0; i < 50; i++) {
                    if (Boolean.TRUE.equals(isConn.invoke(sm))) {
                        break;
                    }
                    Thread.sleep(100);
                }
            } catch (Throwable t) {
                Log.d(TAG, "isConnected poll: " + t);
            }
            for (int i = 0; i < 50 && carFn == null; i++) {
                try {
                    carFn = car.getClass().getMethod("getICarFunction").invoke(car);
                } catch (Throwable t) {
                    Thread.sleep(100);
                }
            }
            if (carFn == null) {
                throw new IllegalStateException("getICarFunction timeout");
            }
            Log.i(TAG, "adaptapi conectado: " + carFn.getClass().getName());
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "connect failed", t);
            carFn = null;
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
        carFn = null;
    }

    public static boolean isConnected() {
        if (carFn == null && appCtx != null
                && System.currentTimeMillis() - lastConnectTry > 2_000) {
            connect(appCtx);
        }
        return carFn != null;
    }

    private static Object call(String name, Object... args) throws Throwable {
        if (!isConnected()) {
            throw new IllegalStateException("adaptapi não conectado");
        }
        Class<?>[] types = new Class<?>[args.length];
        for (int i = 0; i < args.length; i++) {
            types[i] = args[i] instanceof Integer ? int.class
                    : args[i] instanceof int[] ? int[].class : Object.class;
        }
        // Resolve na interface pública: invocar método herdado num impl
        // package-private falha com IllegalAccessException
        Method m = Class.forName("com.ecarx.xui.adaptapi.car.base.ICarFunction")
                .getMethod(name, types);
        return m.invoke(carFn, args);
    }

    /** FunctionStatus (active/notactive/notavailable/error) ou "n/a". */
    public static String status(int func) {
        try {
            Object s = call("isFunctionSupported", func);
            return s instanceof Enum ? ((Enum<?>) s).name() : String.valueOf(s);
        } catch (Throwable t) {
            return "err: " + msg(t);
        }
    }

    public static int[] supportedValues(int func) {
        try {
            return (int[]) call("getSupportedFunctionValue", func);
        } catch (Throwable t) {
            return null;
        }
    }

    public static int[] supportedZones(int func) {
        try {
            return (int[]) call("getSupportedFunctionZones", func);
        } catch (Throwable t) {
            return null;
        }
    }

    public static Integer getFunc(int func, int zone) {
        try {
            Object v = call("getFunctionValue", func, zone);
            return v instanceof Number ? ((Number) v).intValue() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** "ok" ou mensagem de erro — o caller mostra no log da tela. */
    public static String setFunc(int func, int zone, int value) {
        try {
            Object r = call("setFunctionValue", func, zone, value);
            return Boolean.TRUE.equals(r) ? "ok" : "retornou false";
        } catch (Throwable t) {
            return "err: " + msg(t);
        }
    }

    private static String msg(Throwable t) {
        Throwable c = t.getCause() != null ? t.getCause() : t;
        String m = c.getMessage();
        return c.getClass().getSimpleName() + (m != null ? ": " + m : "");
    }
}
