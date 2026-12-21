package dev.jelly.sentinel.car

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/// Roda em processo com uid de shell (via Shizuku.bindUserService):
/// - `cmd wifi start-softap`/`stop-softap` ligam o hotspot real do sistema
///   (SSID/senha já salvos — a central reconecta sozinha);
/// - o proxy A2DP tem privilégio pra disconnect()/connect(), que exigem
///   BLUETOOTH_PRIVILEGED e falhariam no processo normal do app.
class CarShellService(private val ctx: Context) : ICarShellService.Stub() {

    private fun cmd(vararg args: String): Int = try {
        val p = Runtime.getRuntime().exec(args)
        val out = p.inputStream.bufferedReader().readText().trim()
        val done = p.waitFor(10, TimeUnit.SECONDS)
        if (!done) { p.destroy(); -1 } else p.exitValue()
    } catch (_: Exception) { -1 }

    override fun startSoftap(): Int = cmd("cmd", "wifi", "start-softap")
    override fun stopSoftap(): Int = cmd("cmd", "wifi", "stop-softap")

    private fun withA2dp(address: String, block: (BluetoothProfile, BluetoothDevice) -> Unit) {
        val adapter = try {
            ctx.getSystemService(BluetoothManager::class.java)?.adapter
        } catch (_: Exception) { null } ?: return
        val latch = CountDownLatch(1)
        var proxy: BluetoothProfile? = null
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(p: Int, pr: BluetoothProfile) {
                proxy = pr; latch.countDown()
            }
            override fun onServiceDisconnected(p: Int) {}
        }
        try {
            if (!adapter.getProfileProxy(ctx, listener, BluetoothProfile.A2DP)) return
            if (!latch.await(3, TimeUnit.SECONDS) || proxy == null) return
            block(proxy!!, adapter.getRemoteDevice(address))
        } catch (_: Exception) {
        } finally {
            try { adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy) } catch (_: Exception) {}
        }
    }

    override fun setA2dpConnected(address: String, connect: Boolean): Boolean {
        var ok = false
        withA2dp(address) { proxy, device ->
            try {
                val m = proxy.javaClass.getMethod(
                    if (connect) "connect" else "disconnect", BluetoothDevice::class.java
                )
                ok = (m.invoke(proxy, device) as? Boolean) ?: false
            } catch (_: Exception) {}
        }
        return ok
    }

}
