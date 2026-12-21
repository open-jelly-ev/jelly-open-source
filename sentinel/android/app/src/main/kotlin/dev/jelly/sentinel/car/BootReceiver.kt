package dev.jelly.sentinel.car

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/// Religa o serviço no boot e no ACL_CONNECTED (broadcast isento das
/// restrições de receivers em manifest). Se o sistema bloquear o start do
/// foreground service, o app reestabelece ao ser aberto.
class BootReceiver : BroadcastReceiver() {
    companion object { private const val TAG = "BootReceiver" }

    override fun onReceive(ctx: Context, intent: Intent) {
        val p = CarPrefs.get(ctx)
        if (CarPrefs.carAddr(p).isEmpty() || !CarPrefs.serviceEnabled(p)) return
        try {
            androidx.core.content.ContextCompat.startForegroundService(
                ctx, Intent(ctx, CarCompanionService::class.java)
            )
        } catch (e: Exception) {
            Log.w(TAG, "startForegroundService: $e")
        }
    }
}
