package dev.jelly.sentinel.car

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.util.Log

/// Vigia a conexão Bluetooth do dispositivo do carro: proxies de perfil
/// (A2DP/HFP) + broadcast ACL. Emite onCarChanged(connected) nas transições.
class BluetoothWatcher(
    private val ctx: Context,
    private val handler: Handler,
    private val onCarChanged: (Boolean) -> Unit,
) {
    companion object {
        private const val TAG = "BtWatcher"
        private const val A2DP_STATE = "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED"
    }

    private var adapter: BluetoothAdapter? = null
    private val proxies = mutableMapOf<Int, BluetoothProfile>()
    private var connected = false
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val device = if (Build.VERSION.SDK_INT >= 33) {
                i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
            if (!isCarDevice(device)) return
            when (i.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> setConnected(true)
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> setConnected(false)
                else -> checkProfiles()
            }
        }
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            proxies[profile] = proxy
            checkProfiles()
        }
        override fun onServiceDisconnected(profile: Int) {
            proxies.remove(profile)
            checkProfiles()
        }
    }

    fun start() {
        adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) {
            Log.w(TAG, "sem BluetoothAdapter")
            return
        }
        for (p in intArrayOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET)) {
            try {
                adapter?.getProfileProxy(ctx, profileListener, p)
            } catch (e: Exception) {
                Log.w(TAG, "profileProxy $p: $e")
            }
        }
        val f = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(A2DP_STATE)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED)
        } else {
            ctx.registerReceiver(receiver, f)
        }
        registered = true
        checkProfiles()
    }

    fun stop() {
        if (registered) {
            try { ctx.unregisterReceiver(receiver) } catch (_: Exception) {}
            registered = false
        }
        for ((p, proxy) in proxies) {
            try { adapter?.closeProfileProxy(p, proxy) } catch (_: Exception) {}
        }
        proxies.clear()
    }

    private fun isCarDevice(d: BluetoothDevice?): Boolean {
        if (d == null) return false
        val want = CarPrefs.carAddr(CarPrefs.get(ctx))
        return want.isNotEmpty() && d.address.equals(want, ignoreCase = true)
    }

    private fun checkProfiles() {
        val want = CarPrefs.carAddr(CarPrefs.get(ctx))
        if (want.isEmpty()) return
        var any = false
        for (proxy in proxies.values) {
            try {
                for (d in proxy.connectedDevices) {
                    if (d.address.equals(want, ignoreCase = true)) { any = true; break }
                }
            } catch (e: Exception) {
                Log.w(TAG, "connectedDevices: $e")
            }
            if (any) break
        }
        setConnected(any)
    }

    private fun setConnected(v: Boolean) {
        if (v == connected) return
        connected = v
        Log.i(TAG, "carConnected=$v")
        handler.post { onCarChanged(v) }
    }
}
