package dev.jelly.sentinel.car

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.Handler
import android.util.Log

/// Dispara play na MediaSession do app de música escolhido. Requer o acesso
/// especial "acesso a notificações" (NotificationListener habilitado) pra
/// enxergar as sessões de terceiros; sem ele, o fallback é lançar o app.
object MusicTargets {
    private const val TAG = "MusicTargets"
    private const val RETRIES = 6
    private const val RETRY_MS = 1500L

    fun notificationAccessEnabled(ctx: Context): Boolean =
        android.provider.Settings.Secure.getString(
            ctx.contentResolver, "enabled_notification_listeners"
        )?.contains(ctx.packageName) == true

    fun play(ctx: Context, handler: Handler, pkg: String) {
        attempt(ctx, handler, pkg, 0)
    }

    private fun attempt(ctx: Context, handler: Handler, pkg: String, n: Int) {
        if (tryPlay(ctx, pkg)) {
            Log.i(TAG, "play enviado a $pkg")
            return
        }
        if (n == 0) {
            try {
                ctx.startActivity(
                    ctx.packageManager.getLaunchIntentForPackage(pkg)
                        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) { Log.w(TAG, "launch $pkg: $e") }
        }
        if (n < RETRIES) {
            handler.postDelayed({ attempt(ctx, handler, pkg, n + 1) }, RETRY_MS)
        } else {
            Log.w(TAG, "sessão de $pkg não encontrada")
        }
    }

    private fun tryPlay(ctx: Context, pkg: String): Boolean {
        val msm = ctx.getSystemService(MediaSessionManager::class.java) ?: return false
        val sessions = try {
            msm.getActiveSessions(ComponentName(ctx, CarNotificationListener::class.java))
        } catch (e: SecurityException) {
            Log.w(TAG, "sem acesso a notificações: $e")
            return false
        } catch (e: Exception) {
            Log.w(TAG, "getActiveSessions: $e")
            return false
        }
        for (s in sessions) {
            if (s.packageName == pkg) {
                try {
                    MediaController(ctx, s.sessionToken).transportControls.play()
                    return true
                } catch (e: Exception) { Log.w(TAG, "play $pkg: $e") }
            }
        }
        return false
    }
}
