package dev.jelly.sentinel.car

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.app.PendingIntent
import android.os.Handler
import android.util.Log
import android.view.KeyEvent

/// MediaSession "roteadora": enquanto ativa, as teclas de mídia do carro
/// (AVRCP play/pause) chegam aqui em vez de disparar o último app de música.
/// O serviço decide engolir (nada toca) ou rotear pro app escolhido.
class CarMediaRouter(
    private val ctx: Context,
    private val handler: Handler,
    private val onMediaKey: (Int) -> Unit,
) {
    companion object { private const val TAG = "CarMediaRouter" }

    private var session: MediaSession? = null
    private var buttonPi: PendingIntent? = null
    var active = false
        private set

    fun activate() {
        if (session == null) {
            session = MediaSession(ctx, "Ex2CarRouter").apply {
                setCallback(object : MediaSession.Callback() {
                    override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                        val ev = if (android.os.Build.VERSION.SDK_INT >= 33) {
                            mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                        }
                        val code = ev?.keyCode ?: return true
                        if (ev.action == KeyEvent.ACTION_DOWN) {
                            handler.post { onMediaKey(code) }
                        }
                        return true
                    }
                }, handler)
            }
        }
        session?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
                )
                // PLAYING garante prioridade no roteamento das teclas de
                // mídia — efeito colateral conhecido: um controle "tocando"
                // fantasma aparece na sombra de notificação enquanto ativo
                .setState(PlaybackState.STATE_PLAYING, 0, 0f)
                .build()
        )
        session?.isActive = true
        try {
            val am = ctx.getSystemService(AudioManager::class.java)
            val pi = PendingIntent.getBroadcast(
                ctx, 0,
                Intent(Intent.ACTION_MEDIA_BUTTON).setClass(ctx, MediaKeyReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            @Suppress("DEPRECATION")
            am?.registerMediaButtonEventReceiver(pi)
            buttonPi = pi
        } catch (e: Exception) {
            Log.w(TAG, "registerMediaButtonEventReceiver: $e")
        }
        active = true
    }

    fun deactivate() {
        session?.isActive = false
        try {
            @Suppress("DEPRECATION")
            buttonPi?.let { ctx.getSystemService(AudioManager::class.java)?.unregisterMediaButtonEventReceiver(it) }
        } catch (_: Exception) {}
        active = false
    }

    fun release() {
        deactivate()
        session?.release()
        session = null
    }
}
