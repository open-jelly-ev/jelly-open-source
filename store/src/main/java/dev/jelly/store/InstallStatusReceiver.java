package dev.jelly.store;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.util.Log;
import android.widget.Toast;

public final class InstallStatusReceiver extends BroadcastReceiver {

    private static final String TAG = "JellyStore";

    /** MainActivity registra enquanto está em foreground pra atualizar a UI. */
    public static Runnable onInstallFinished;

    @Override
    public void onReceive(Context ctx, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE);
        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        String pkg = intent.getStringExtra("pkg");
        Log.i(TAG, "install status=" + status + " pkg=" + pkg + " msg=" + msg);

        switch (status) {
            case PackageInstaller.STATUS_SUCCESS:
                toast(ctx, (pkg == null ? "App" : pkg) + " instalado");
                break;
            case PackageInstaller.STATUS_PENDING_USER_ACTION:
                // sistema pediu confirmação; o intent da confirmação vem em EXTRA_INTENT
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(confirm);
                }
                return;
            default:
                toast(ctx, "Falha ao instalar " + (pkg == null ? "" : pkg)
                        + (msg == null ? "" : ": " + msg));
        }

        Runnable r = onInstallFinished;
        if (r != null) r.run();
    }

    private static void toast(Context ctx, String s) {
        Toast.makeText(ctx, s, Toast.LENGTH_LONG).show();
    }
}
