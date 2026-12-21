package dev.jelly.netprobe;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Autostart: BOOT_COMPLETED -> sobe o ProbeService (foreground). */
public final class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "BootReceiver";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String action = intent != null ? intent.getAction() : "";
        Log.i(TAG, "onReceive: " + action);
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)) {
            Intent svc = new Intent(ctx, ProbeService.class);
            try {
                ctx.startForegroundService(svc);
            } catch (Throwable t) {
                Log.e(TAG, "startForegroundService failed", t);
            }
        }
    }
}
