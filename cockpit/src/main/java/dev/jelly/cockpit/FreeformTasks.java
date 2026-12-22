package dev.jelly.cockpit;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.os.IBinder;
import android.provider.Settings;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Freeform multi-window do Android 9 (feature stock do framework):
 * habilita `enable_freeform_support` em Settings.Global, lança apps em
 * windowingMode 5 via `am start`, rastreia a task e posiciona/redimensiona
 * sobre os slots do dashboard. Comandos `am` com fallback reflexivo no
 * binder de activity (assinaturas variam entre builds).
 */
public final class FreeformTasks {
    private static final String TAG = "Cockpit";

    // FREEFORM_WORKSPACE_STACK_ID do ActivityManager internals
    private static final int FREEFORM_STACK_ID = 2;
    // WINDOWING_MODE_FREEFORM do Android 9
    private static final int WINDOWING_MODE_FREEFORM = 5;

    private FreeformTasks() {
    }

    /** Habilita o suporte a freeform (persiste em Settings.Global). */
    public static void ensureFreeform(Context ctx) {
        try {
            Settings.Global.putInt(ctx.getContentResolver(),
                    "enable_freeform_support", 1);
            // ajuda apps sem flag resizable a aceitarem a janela freeform
            Settings.Global.putInt(ctx.getContentResolver(),
                    "force_resizable_activities", 1);
        } catch (Throwable t) {
            Log.w(TAG, "ensureFreeform: " + t);
        }
    }

    /** Lança o launcher intent do pacote numa task freeform. */
    public static boolean launchHosted(Context ctx, String pkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            Intent it = pm.getLaunchIntentForPackage(pkg);
            if (it == null || it.getComponent() == null) {
                Log.w(TAG, "launchHosted: sem launcher intent p/ " + pkg);
                return false;
            }
            String comp = it.getComponent().flattenToShortString();
            int rc = exec("am", "start", "-n", comp,
                    "--windowingMode", String.valueOf(WINDOWING_MODE_FREEFORM));
            Log.i(TAG, "launchHosted " + comp + " rc=" + rc);
            return rc == 0;
        } catch (Throwable t) {
            Log.e(TAG, "launchHosted " + pkg, t);
            return false;
        }
    }

    /** taskId da task cuja baseIntent é o pacote, ou -1. */
    public static int findTaskId(Context ctx, String pkg) {
        try {
            ActivityManager am =
                    (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(100);
            if (tasks == null) {
                return -1;
            }
            for (ActivityManager.RunningTaskInfo t : tasks) {
                Intent base = t.baseIntent;
                if (base != null && base.getComponent() != null
                        && pkg.equals(base.getComponent().getPackageName())) {
                    return t.id;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "findTaskId: " + t);
        }
        return -1;
    }

    /** Redimensiona a task para o rect em coordenadas de tela. */
    public static boolean resizeTask(int taskId, Rect b) {
        int rc = exec("am", "task", "resize", String.valueOf(taskId),
                String.valueOf(b.left), String.valueOf(b.top),
                String.valueOf(b.right), String.valueOf(b.bottom));
        if (rc == 0) {
            return true;
        }
        // fallback: binder reflexivo (resizeMode varia entre builds)
        Object am = ams();
        return callAms(am, "resizeTask", taskId, b)
                || callAms(am, "resizeTask", taskId, b, 0);
    }

    /** Move a task para a stack freeform (quando o launch não honrou o modo). */
    public static boolean moveToFreeform(int taskId) {
        return callAms(ams(), "moveTaskToStack", taskId, FREEFORM_STACK_ID, true);
    }

    /** Fecha a task hospedada. */
    public static boolean removeTask(int taskId) {
        int rc = exec("am", "task", "remove", String.valueOf(taskId));
        if (rc == 0) {
            return true;
        }
        return callAms(ams(), "removeTask", taskId);
    }

    // ------------------------------------------------------------ internos

    private static int exec(String... cmd) {
        Process p = null;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            drainAsync(p);
            if (p.waitFor(1500, TimeUnit.MILLISECONDS)) {
                return p.exitValue();
            }
        } catch (Throwable t) {
            Log.w(TAG, "exec " + cmd[0] + ": " + t);
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
        return -1;
    }

    /** Drena a saída do processo — sem isso um `am` verboso trava no pipe. */
    private static void drainAsync(final Process p) {
        final java.io.InputStream in = p.getInputStream();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    byte[] buf = new byte[4096];
                    while (in.read(buf) != -1) {
                        // descarta
                    }
                } catch (Throwable t) {
                    // processo morreu — normal
                }
            }
        }).start();
    }

    /** IActivityManager via ServiceManager.getService("activity"). */
    private static Object ams() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Object binder = sm.getMethod("getService", String.class)
                    .invoke(null, "activity");
            Class<?> stub = Class.forName("android.app.IActivityManager$Stub");
            return stub.getMethod("asInterface", IBinder.class)
                    .invoke(null, binder);
        } catch (Throwable t) {
            Log.w(TAG, "ams: " + t);
            return null;
        }
    }

    /** Chama método do binder por nome+aridade, tentando as sobrecargas. */
    private static boolean callAms(Object am, String name, Object... args) {
        if (am == null) {
            return false;
        }
        for (Method m : am.getClass().getMethods()) {
            if (!m.getName().equals(name)
                    || m.getParameterTypes().length != args.length) {
                continue;
            }
            try {
                m.invoke(am, args);
                return true;
            } catch (Throwable t) {
                // assinatura errada — tenta a próxima sobrecarga
            }
        }
        Log.w(TAG, "callAms " + name + ": sem sobrecarga compatível");
        return false;
    }
}
