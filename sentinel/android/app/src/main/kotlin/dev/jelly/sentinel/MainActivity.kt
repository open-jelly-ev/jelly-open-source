package dev.jelly.sentinel

import dev.jelly.sentinel.car.CarBridgeApi
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {
    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        CarBridgeApi.attach(this)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CarBridgeApi.METHODS)
            .setMethodCallHandler(CarBridgeApi)
        EventChannel(flutterEngine.dartExecutor.binaryMessenger, CarBridgeApi.EVENTS)
            .setStreamHandler(CarBridgeApi)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        CarBridgeApi.pushState(this)
    }

    override fun onDestroy() {
        CarBridgeApi.detachActivity()
        super.onDestroy()
    }
}
