package dev.jelly.sentinel.car

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler

/// MethodChannel `jelly_sentinel/car` + EventChannel `jelly_sentinel/car_events`:
/// ponte entre a aba "Carro" em Flutter e o CarCompanionService nativo.
object CarBridgeApi : MethodCallHandler, EventChannel.StreamHandler {

    const val METHODS = "jelly_sentinel/car"
    const val EVENTS = "jelly_sentinel/car_events"

    private var sink: EventChannel.EventSink? = null
    private var activity: Activity? = null

    fun attach(activity: Activity) { this.activity = activity }
    fun detachActivity() { this.activity = null }

    override fun onListen(args: Any?, events: EventChannel.EventSink) { sink = events }
    override fun onCancel(args: Any?) { sink = null }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    fun pushState(ctx: Context) {
        val s = sink ?: return
        val app = ctx.applicationContext
        mainHandler.post { s.success(stateMap(app)) }
    }

    fun stateMap(ctx: Context): Map<String, Any?> {
        val base = mutableMapOf<String, Any?>(
            "running" to CarCompanionService.running,
            "shizukuInstalled" to ShizukuSupport.installed,
            "shizukuGranted" to ShizukuSupport.granted,
            "notifAccess" to MusicTargets.notificationAccessEnabled(ctx),
            "carConfigured" to CarPrefs.carAddr(CarPrefs.get(ctx)).isNotEmpty(),
            "fullScreenIntent" to canFullScreenIntent(ctx),
            "perms" to permissionMap(ctx),
        )
        // estado vivo do serviço, quando rodando
        CarCompanionService.instance?.stateMap()?.let { base.putAll(it) }
        return base
    }

    private fun permissionMap(ctx: Context): Map<String, Boolean> {
        fun granted(p: String) =
            ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
        val m = mutableMapOf<String, Boolean>()
        if (Build.VERSION.SDK_INT >= 31) m["bluetooth"] = granted(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) m["notifications"] = granted(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT >= 33) m["nearbyWifi"] = granted(Manifest.permission.NEARBY_WIFI_DEVICES)
        m["location"] = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        return m
    }

    private fun canFullScreenIntent(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 34) {
            ctx.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true
        } else true

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        val ctx = activity ?: run {
            result.error("no_activity", "activity indisponível", null)
            return
        }
        when (call.method) {
            "getState" -> result.success(stateMap(ctx))
            "getPrefs" -> result.success(CarPrefs.toMap(ctx))
            "setPrefs" -> {
                @Suppress("UNCHECKED_CAST")
                CarPrefs.write(ctx, (call.arguments as? Map<String, Any?>) ?: emptyMap<String, Any?>())
                pushState(ctx)
                result.success(null)
            }
            "listBondedDevices" -> result.success(bondedDevices())
            "requestPermissions" -> {
                requestPermissions(ctx)
                result.success(null)
            }
            "requestShizuku" -> {
                ShizukuSupport.requestPermission()
                result.success(ShizukuSupport.granted)
            }
            "openSettings" -> {
                openSettings(ctx, call.arguments as? String ?: "")
                result.success(null)
            }
            "setRunning" -> {
                val on = call.arguments as? Boolean ?: false
                // persiste: BootReceiver respeita na próxima conexão/boot
                CarPrefs.get(ctx).edit()
                    .putBoolean(CarPrefs.KEY_SERVICE_ENABLED, on).apply()
                val i = Intent(ctx, CarCompanionService::class.java)
                if (on) {
                    ContextCompat.startForegroundService(ctx, i)
                } else {
                    ctx.stopService(i)
                }
                result.success(null)
            }
            "testDialog" -> {
                ctx.startService(
                    Intent(ctx, CarCompanionService::class.java)
                        .setAction(CarCompanionService.ACTION_TEST_DIALOG)
                )
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    private fun bondedDevices(): List<Map<String, String>> {
        return try {
            BluetoothAdapter.getDefaultAdapter()?.bondedDevices?.map {
                mapOf("name" to (it.name ?: "?"), "address" to it.address)
            }?.sortedBy { it["name"] } ?: emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }
    }

    private fun requestPermissions(activity: Activity) {
        val want = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            want += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= 33) {
            want += Manifest.permission.POST_NOTIFICATIONS
            want += Manifest.permission.NEARBY_WIFI_DEVICES
        }
        want += Manifest.permission.ACCESS_FINE_LOCATION
        val missing = want.filter {
            ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(activity, missing.toTypedArray(), 4201)
        }
    }

    private fun openSettings(ctx: Context, kind: String) {
        val i = when (kind) {
            "notifAccess" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "battery" -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            "notifications" -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            "fullScreen" -> if (Build.VERSION.SDK_INT >= 34) {
                Intent("android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT")
                    .setData(android.net.Uri.parse("package:${ctx.packageName}"))
            } else null
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "app" -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(android.net.Uri.parse("package:${ctx.packageName}"))
            else -> null
        } ?: return
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { ctx.startActivity(i) } catch (_: Exception) {}
    }
}
