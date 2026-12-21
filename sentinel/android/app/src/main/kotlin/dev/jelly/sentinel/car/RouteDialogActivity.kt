package dev.jelly.sentinel.car

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer

/// Diálogo "usar o áudio do carro?" aberto via full-screen intent quando o
/// carro conecta. Timeout → default seguro (manter no celular = nada toca).
class RouteDialogActivity : Activity() {

    private var timer: CountDownTimer? = null
    private var answered = false

    // o serviço fecha o diálogo quando o carro desconecta
    private val dismissReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: Intent) { finish() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        val f = android.content.IntentFilter(CarCompanionService.ACTION_DIALOG_DISMISS)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(dismissReceiver, f, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(dismissReceiver, f)
        }
        val timeoutS = CarPrefs.timeoutS(CarPrefs.get(this))
        val dialog = AlertDialog.Builder(this)
            .setTitle("Carro conectou")
            .setMessage("Usar o áudio do carro?\n\nEscolhendo automaticamente em ${timeoutS}s…")
            .setCancelable(false)
            .create()
        val view = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val countdown = android.widget.TextView(this)
        view.addView(countdown)
        fun btn(label: String, choice: String) {
            view.addView(android.widget.Button(this).apply {
                text = label
                setOnClickListener { answer(choice); dialog.dismiss() }
            })
        }
        btn("YouTube Music", CarCompanionService.CHOICE_YTMUSIC)
        btn("Spotify", CarCompanionService.CHOICE_SPOTIFY)
        btn("Manter no celular", CarCompanionService.CHOICE_PHONE)
        dialog.setView(view)
        dialog.setOnDismissListener { if (!answered) answer(CarCompanionService.CHOICE_PHONE) }
        dialog.show()

        timer = object : CountDownTimer(timeoutS * 1000L, 1000) {
            override fun onTick(ms: Long) { countdown.text = "Resposta em ${ms / 1000 + 1}s" }
            override fun onFinish() { dialog.dismiss() }
        }.start()
    }

    private fun answer(choice: String) {
        if (answered) return
        answered = true
        timer?.cancel()
        startService(
            Intent(this, CarCompanionService::class.java)
                .setAction(CarCompanionService.ACTION_ROUTE_CHOICE)
                .putExtra(CarCompanionService.EXTRA_CHOICE, choice)
        )
        finish()
    }

    override fun onDestroy() {
        timer?.cancel()
        try { unregisterReceiver(dismissReceiver) } catch (_: Exception) {}
        if (!answered) answer(CarCompanionService.CHOICE_PHONE)
        super.onDestroy()
    }
}
