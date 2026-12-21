package dev.jelly.sentinel.car

import android.service.notification.NotificationListenerService

/// NotificationListener "vazio": existe só pra que o usuário possa conceder
/// o acesso especial "acesso a notificações", requisito do
/// MediaSessionManager.getActiveSessions() pra enxergar sessões do
/// YouTube Music/Spotify e mandar play via MediaController.
class CarNotificationListener : NotificationListenerService()
