package dev.jelly.sentinel.car

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import rikka.shizuku.Shizuku

/// Integração opcional com Shizuku. Com ele:
/// - hotspot real do sistema (`cmd wifi start-softap` — SSID/senha salvos);
/// - disconnect/reconnect do perfil A2DP (resolve o "sequestro" de áudio).
/// Tudo degrada silenciosamente quando indisponível.
object ShizukuSupport {
    private const val TAG = "ShizukuSupport"

    val installed: Boolean
        get() = try { Shizuku.pingBinder() } catch (_: Throwable) { false }

    val granted: Boolean
        get() = installed && try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) { false }

    fun requestPermission() {
        try { Shizuku.requestPermission(0) } catch (e: Throwable) { Log.w(TAG, "requestPermission: $e") }
    }

    // -------------------------------------------------------- UserService

    private var shellService: ICarShellService? = null
    private var binding = false
    private val bindLock = Object()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            synchronized(bindLock) {
                shellService = ICarShellService.Stub.asInterface(binder)
                binding = false
                bindLock.notifyAll()
            }
        }
        override fun onServiceDisconnected(name: ComponentName) {
            synchronized(bindLock) { shellService = null }
        }
        override fun onBindingDied(name: ComponentName) {
            synchronized(bindLock) { shellService = null; binding = false }
        }
    }

    private fun shell(ctx: Context): ICarShellService? {
        if (!granted) return null
        synchronized(bindLock) {
            if (shellService != null) return shellService
            if (binding) {
                try { bindLock.wait(3000) } catch (_: InterruptedException) {}
                return shellService
            }
            binding = true
        }
        try {
            val args = Shizuku.UserServiceArgs(
                ComponentName(ctx.packageName, CarShellService::class.java.name)
            ).daemon(false).processNameSuffix("car_shell").version(1)
            Shizuku.bindUserService(args, connection)
        } catch (e: Throwable) {
            Log.w(TAG, "bindUserService: $e")
            synchronized(bindLock) { binding = false }
            return null
        }
        synchronized(bindLock) {
            if (shellService == null) {
                try { bindLock.wait(3000) } catch (_: InterruptedException) {}
            }
            if (shellService == null) {
                // bind falhou sem callback: libera pra próxima tentativa
                binding = false
                try {
                    Shizuku.unbindUserService(
                        Shizuku.UserServiceArgs(
                            ComponentName(ctx.packageName, CarShellService::class.java.name)
                        ).daemon(false).processNameSuffix("car_shell").version(1),
                        connection, true
                    )
                } catch (_: Throwable) {}
            }
            return shellService
        }
    }

    fun startSoftap(ctx: Context): Boolean =
        try { shell(ctx)?.startSoftap() == 0 }
        catch (e: Throwable) { Log.w(TAG, "startSoftap: $e"); false }

    fun stopSoftap(ctx: Context): Boolean =
        try { shell(ctx)?.stopSoftap() == 0 }
        catch (e: Throwable) { Log.w(TAG, "stopSoftap: $e"); false }

    fun setA2dpConnected(ctx: Context, address: String, connect: Boolean): Boolean =
        try { shell(ctx)?.setA2dpConnected(address, connect) ?: false }
        catch (e: Throwable) { Log.w(TAG, "a2dp: $e"); false }
}
