package dev.jelly.sentinel.car

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/// Canais e builders de notificação do Car Companion.
object CarNotifications {
    const val CH_FG = "car_fg"
    const val CH_ROUTE = "car_route"
    const val ID_FG = 4100
    const val ID_ROUTE = 4101

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CH_FG, "Companion do carro", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ROUTE, "Áudio do carro", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    fun foregroundNotification(ctx: Context, carName: String): Notification {
        val pi = PendingIntent.getActivity(
            ctx, 0,
            ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                ?: Intent(),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(ctx, CH_FG)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Companion do carro ativo")
            .setContentText(if (carName.isEmpty()) "Aguardando conexão Bluetooth" else "Monitorando $carName")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    /// Intent direto pro serviço (não broadcast): chega mesmo se o receiver
    /// dinâmico não existir e não é spoofável por outros apps.
    fun choiceIntent(ctx: Context, choice: String, reqCode: Int): PendingIntent {
        val i = Intent(ctx, CarCompanionService::class.java)
            .setAction(CarCompanionService.ACTION_ROUTE_CHOICE)
            .putExtra(CarCompanionService.EXTRA_CHOICE, choice)
        return PendingIntent.getForegroundService(
            ctx, reqCode, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /// Notificação de roteamento: full-screen intent abre o diálogo; os botões
    /// de ação resolvem direto pela notificação (fallback quando o FSI não
    /// pode aparecer — Android 14+/HyperOS).
    fun routeNotification(ctx: Context, carName: String): Notification {
        val dialog = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, RouteDialogActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(ctx, CH_ROUTE)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(carName.ifEmpty { "Carro" } + " conectou")
            .setContentText("Usar o áudio do carro?")
            .setFullScreenIntent(dialog, true)
            .setContentIntent(dialog)
            .addAction(
                Notification.Action.Builder(
                    null, "YouTube Music",
                    choiceIntent(ctx, CarCompanionService.CHOICE_YTMUSIC, 1)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    null, "Spotify",
                    choiceIntent(ctx, CarCompanionService.CHOICE_SPOTIFY, 2)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    null, "Manter no celular",
                    choiceIntent(ctx, CarCompanionService.CHOICE_PHONE, 3)
                ).build()
            )
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .build()
    }

    fun cancelRoute(ctx: Context) {
        ctx.getSystemService(NotificationManager::class.java)?.cancel(ID_ROUTE)
    }
}
