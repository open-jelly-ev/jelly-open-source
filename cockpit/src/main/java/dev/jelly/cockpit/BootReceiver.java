package dev.jelly.cockpit;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Sobe o CockpitService no boot; se "abrir ao ligar" estiver marcado,
 * abre a MainActivity como dashboard.
 */
public final class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context ctx, Intent i) {
        String a = i.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(a)) {
            return;
        }
        ctx.startForegroundService(CockpitService.intent(ctx));
        if (ConfigStore.openOnBoot(ctx)) {
            Intent main = new Intent(ctx, MainActivity.class);
            main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(main);
        }
    }
}
