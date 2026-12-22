package dev.jelly.cockpit;

import android.service.notification.NotificationListenerService;

/**
 * Só existe para habilitar o acesso a notificações do pacote — é esse
 * componente que autoriza o MediaSessionManager.getActiveSessions()
 * usado pelo painel de música. O self-enable acontece no CockpitService
 * via WRITE_SECURE_SETTINGS.
 */
public final class MusicNotificationListener extends NotificationListenerService {
    // sem callbacks: o painel só precisa das media sessions
}
