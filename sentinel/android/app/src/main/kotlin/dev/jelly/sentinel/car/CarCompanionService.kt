package dev.jelly.sentinel.car

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.KeyEvent

/// Coordenador do Car Companion. Em foreground permanente:
/// - detecta conexão BT do carro (BluetoothWatcher)
/// - liga o hotspot (HotspotController)
/// - assume a sessão de mídia pra interceptar o play do carro (CarMediaRouter)
/// - mostra o diálogo "usar áudio do carro?" e roteia pro app escolhido
class CarCompanionService : Service() {
    companion object {
        private const val TAG = "CarCompanion"
        const val ACTION_ROUTE_CHOICE = "dev.jelly.sentinel.car.ROUTE_CHOICE"
        const val ACTION_MEDIA_KEY = "dev.jelly.sentinel.car.MEDIA_KEY"
        const val ACTION_TEST_DIALOG = "dev.jelly.sentinel.car.TEST_DIALOG"
        const val ACTION_DIALOG_DISMISS = "dev.jelly.sentinel.car.DIALOG_DISMISS"
        const val EXTRA_CHOICE = "choice"
        const val CHOICE_YTMUSIC = "ytmusic"
        const val CHOICE_SPOTIFY = "spotify"
        const val CHOICE_PHONE = "phone"
        private const val HOTSPOT_OFF_DELAY_MS = 2 * 60 * 1000L
        // desconexão "de verdade": flaps de perfil (A2DP retry do carro) não
        // contam — só após esse tempo contínuo desconectado a sessão reinicia
        private const val SESSION_END_DELAY_MS = 30 * 1000L

        var running = false
            private set
        var instance: CarCompanionService? = null
            private set
    }

    private lateinit var handler: Handler
    private lateinit var watcher: BluetoothWatcher
    private lateinit var router: CarMediaRouter
    private lateinit var hotspot: HotspotController

    private var carConnected = false
    private var dialogPending = false
    private var forcedDialog = false   // diálogo de teste: vale resposta sem carro
    private var routed = false         // já roteado pro app de música nesta sessão
    private var phoneLocked = false    // usuário disse "celular": suprime diálogo
    private val endSession = Runnable {
        if (!carConnected) {
            phoneLocked = false
            routed = false
        }
    }
    private val hotspotOff = Runnable { if (!carConnected) hotspot.turnOff() }

    override fun onCreate() {
        super.onCreate()
        handler = Handler(Looper.getMainLooper())
        CarNotifications.ensureChannels(this)
        watcher = BluetoothWatcher(this, handler) { onCarChanged(it) }
        router = CarMediaRouter(this, handler) { onMediaKey(it) }
        hotspot = HotspotController(this, handler)
        try {
            rikka.shizuku.Shizuku.addRequestPermissionResultListener { _, _ ->
                CarBridgeApi.pushState(this)
            }
        } catch (_: Throwable) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val carName = CarPrefs.get(this).getString(CarPrefs.KEY_CAR_NAME, "") ?: ""
        startForeground(
            CarNotifications.ID_FG,
            CarNotifications.foregroundNotification(this, carName)
        )
        if (!running) {
            running = true
            instance = this
            watcher.start()
        }
        when (intent?.action) {
            ACTION_MEDIA_KEY -> {
                val ev = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                }
                if (ev?.action == KeyEvent.ACTION_DOWN) onMediaKey(ev.keyCode)
            }
            ACTION_ROUTE_CHOICE ->
                onRouteChoice(intent.getStringExtra(EXTRA_CHOICE) ?: CHOICE_PHONE)
            ACTION_TEST_DIALOG -> showRouteDialog(force = true)
        }
        CarBridgeApi.pushState(this)
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        instance = null
        handler.removeCallbacksAndMessages(null)
        watcher.stop()
        router.release()
        hotspot.turnOff()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------ eventos

    private fun onCarChanged(connected: Boolean) {
        carConnected = connected
        if (connected) {
            handler.removeCallbacks(endSession)
            handler.removeCallbacks(hotspotOff)
            if (CarPrefs.hotspotEnabled(CarPrefs.get(this))) hotspot.turnOn()
            router.activate()
            // phoneLocked suprime o diálogo: evita loop quando o carro tenta
            // reconectar o A2DP depois do usuário escolher "manter no celular"
            if (CarPrefs.alwaysAsk(CarPrefs.get(this)) && !phoneLocked) {
                showRouteDialog()
            }
        } else {
            dialogPending = false
            forcedDialog = false
            CarNotifications.cancelRoute(this)
            // fecha o RouteDialogActivity se ainda estiver aberto
            sendBroadcast(
                Intent(ACTION_DIALOG_DISMISS).setPackage(packageName)
            )
            router.deactivate()
            // a "sessão" só termina depois de uma desconexão contínua; flaps
            // de perfil mantêm phoneLocked/routed (sem loop de diálogo)
            handler.removeCallbacks(endSession)
            handler.postDelayed(endSession, SESSION_END_DELAY_MS)
            handler.postDelayed(hotspotOff, HOTSPOT_OFF_DELAY_MS)
        }
        CarBridgeApi.pushState(this)
    }

    /// O carro (ou o MediaKeyReceiver) mandou uma tecla de mídia. Enquanto o
    /// diálogo está pendente — ou o usuário escolheu "manter no celular" —
    /// engolimos o play pra nada começar a tocar sozinho.
    private fun onMediaKey(keyCode: Int) {
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                Log.i(TAG, "play/pause do carro: pending=$dialogPending routed=$routed locked=$phoneLocked")
                if (carConnected && !dialogPending && !routed && !phoneLocked &&
                    !CarPrefs.alwaysAsk(CarPrefs.get(this))
                ) {
                    // modo sem diálogo: roteia direto pro app padrão
                    onRouteChoice(defaultChoice())
                }
            }
        }
        // demais teclas: engolidas enquanto a roteadora está ativa (intencional)
    }

    private var dialogTimeout = Runnable {
        if (dialogPending) onRouteChoice(CHOICE_PHONE)
    }

    private fun showRouteDialog(force: Boolean = false) {
        if (!carConnected && !force) return
        if (dialogPending) return
        dialogPending = true
        forcedDialog = force && !carConnected
        val carName = CarPrefs.get(this).getString(CarPrefs.KEY_CAR_NAME, "") ?: ""
        getSystemService(android.app.NotificationManager::class.java)
            .notify(CarNotifications.ID_ROUTE, CarNotifications.routeNotification(this, carName))
        // timeout no serviço também — se o diálogo não puder aparecer
        // (FSI negado), o default seguro ainda é aplicado
        handler.removeCallbacks(dialogTimeout)
        handler.postDelayed(
            dialogTimeout,
            CarPrefs.timeoutS(CarPrefs.get(this)) * 1000L + 2000
        )
        CarBridgeApi.pushState(this)
    }

    private fun defaultChoice() = when (CarPrefs.defaultMusic(CarPrefs.get(this))) {
        CarPrefs.MUSIC_SPOTIFY -> CHOICE_SPOTIFY
        else -> CHOICE_YTMUSIC
    }

    private fun onRouteChoice(choice: String) {
        // resposta tardia com o carro já fora: só o "celular" (inócuo) passa
        if (!carConnected && !forcedDialog && choice != CHOICE_PHONE) return
        if (!dialogPending && routed) return
        dialogPending = false
        forcedDialog = false
        handler.removeCallbacks(dialogTimeout)
        CarNotifications.cancelRoute(this)
        val carAddr = CarPrefs.carAddr(CarPrefs.get(this))
        when (choice) {
            CHOICE_YTMUSIC, CHOICE_SPOTIFY -> {
                routed = true
                phoneLocked = false
                router.deactivate()
                val pkg = if (choice == CHOICE_SPOTIFY) CarPrefs.MUSIC_SPOTIFY else CarPrefs.MUSIC_YTMUSIC
                // se o A2DP foi desligado antes ("manter no celular" c/ Shizuku), reconecta
                Thread {
                    ShizukuSupport.setA2dpConnected(this, carAddr, true)
                }.start()
                MusicTargets.play(this, handler, pkg)
            }
            else -> {
                // manter no celular: engole plays; com Shizuku desconecta o
                // A2DP de vez (reconexões do carro não reabrem o diálogo
                // graças ao phoneLocked)
                phoneLocked = true
                if (ShizukuSupport.granted && carAddr.isNotEmpty()) {
                    Thread { ShizukuSupport.setA2dpConnected(this, carAddr, false) }.start()
                }
            }
        }
        CarBridgeApi.pushState(this)
    }

    // ------------------------------------------------------------ estado

    fun stateMap(): Map<String, Any?> {
        val p = CarPrefs.get(this)
        return mapOf(
            "running" to running,
            "carConnected" to carConnected,
            "dialogPending" to dialogPending,
            "routed" to routed,
            "phoneLocked" to phoneLocked,
            "hotspotOn" to hotspot.on,
            "hotspotBackend" to hotspot.backend,
            "hotspotSsid" to hotspot.ssid,
            "hotspotPass" to hotspot.pass,
            "shizukuInstalled" to ShizukuSupport.installed,
            "shizukuGranted" to ShizukuSupport.granted,
            "notifAccess" to MusicTargets.notificationAccessEnabled(this),
            "carConfigured" to CarPrefs.carAddr(p).isNotEmpty(),
        )
    }
}
