package dev.jelly.sentinel.car

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.view.KeyEvent

/// Fallback legado de media button (registerMediaButtonEventReceiver).
/// Repassa a tecla pro serviço decidir (engolir/rotear).
class MediaKeyReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MEDIA_BUTTON) return
        val ev = if (android.os.Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        } ?: return
        try {
            ctx.startService(
                Intent(ctx, CarCompanionService::class.java)
                    .setAction(CarCompanionService.ACTION_MEDIA_KEY)
                    .putExtra(Intent.EXTRA_KEY_EVENT, ev)
            )
        } catch (_: Exception) {}
    }
}
