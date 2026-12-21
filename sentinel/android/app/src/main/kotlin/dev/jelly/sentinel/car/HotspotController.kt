package dev.jelly.sentinel.car

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.util.Log

/// Liga/desliga o hotspot quando o carro conecta.
///
/// Com Shizuku: `cmd wifi start-softap` liga o hotspot real do sistema —
/// a central reconecta no SSID/senha já salvos.
///
/// Sem Shizuku: LocalOnlyHotspot — a API pública não permite escolher
/// SSID/senha (gerados aleatoriamente), então a central NÃO reconecta
/// sozinha; as credenciais geradas ficam expostas em [ssid]/[pass] e na
/// aba Carro, e o caminho recomendado é instalar o Shizuku.
class HotspotController(private val ctx: Context, private val handler: Handler) {
    companion object { private const val TAG = "Hotspot" }

    var on = false
        private set
    var backend = "nenhum"
        private set
    var ssid = ""
        private set
    var pass = ""
        private set

    @Suppress("DEPRECATION")
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    private val wifi get() = ctx.getSystemService(WifiManager::class.java)

    private var starting = false
    private var wantOn = false   // última intenção vence a corrida turnOn/turnOff

    fun turnOn() {
        wantOn = true
        if (on || starting) return
        starting = true
        Thread {
            val ok = ShizukuSupport.startSoftap(ctx)
            handler.post {
                starting = false
                if (!wantOn) {
                    // desligamento chegou durante o start: desfaz
                    if (ok) Thread { ShizukuSupport.stopSoftap(ctx) }.start()
                    return@post
                }
                if (ok) {
                    Log.i(TAG, "hotspot do sistema ligado")
                    on = true
                    backend = "sistema"
                    CarBridgeApi.pushState(ctx)
                } else {
                    tryLocalOnly()
                }
            }
        }.start()
    }

    fun turnOff() {
        wantOn = false
        if (!on) return
        when (backend) {
            "sistema" -> Thread { ShizukuSupport.stopSoftap(ctx) }.start()
            else -> try { reservation?.close() } catch (e: Exception) {
                Log.w(TAG, "stop local: $e")
            }
        }
        reservation = null
        on = false
        backend = "nenhum"
        ssid = ""
        pass = ""
    }

    @Suppress("DEPRECATION")
    private fun tryLocalOnly() {
        try {
            wifi?.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                    reservation = res
                    on = true
                    backend = "local"
                    ssid = res.softApConfiguration?.ssid ?: ""
                    pass = res.softApConfiguration?.passphrase ?: ""
                    CarBridgeApi.pushState(ctx)
                }
                override fun onStopped() {
                    on = false
                    CarBridgeApi.pushState(ctx)
                }
                override fun onFailed(reason: Int) {
                    Log.w(TAG, "local hotspot failed: $reason")
                }
            }, handler)
        } catch (e: Exception) {
            Log.w(TAG, "startLocalOnlyHotspot: $e")
        }
    }
}
