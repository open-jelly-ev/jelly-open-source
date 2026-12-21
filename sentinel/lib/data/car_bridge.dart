import 'package:flutter/services.dart';

/// Ponte com o serviço nativo do Car Companion
/// (`dev.jelly.sentinel.car.*` no lado Android).
class CarBridge {
  static const _methods = MethodChannel('jelly_sentinel/car');
  static const _events = EventChannel('jelly_sentinel/car_events');

  /// Estado empurrado pelo serviço quando algo muda (conexão BT, hotspot,
  /// permissões, Shizuku…).
  Stream<Map<String, dynamic>> get events => _events
      .receiveBroadcastStream()
      .map((e) => Map<String, dynamic>.from(e as Map));

  Future<Map<String, dynamic>> getState() async =>
      Map<String, dynamic>.from(
          await _methods.invokeMethod('getState') as Map? ?? {});

  Future<Map<String, dynamic>> getPrefs() async =>
      Map<String, dynamic>.from(
          await _methods.invokeMethod('getPrefs') as Map? ?? {});

  Future<void> setPrefs(Map<String, dynamic> prefs) =>
      _methods.invokeMethod('setPrefs', prefs);

  Future<List<({String name, String address})>> listBondedDevices() async {
    final raw = await _methods.invokeMethod('listBondedDevices') as List? ?? [];
    return raw
        .map((d) => (name: '${d['name']}', address: '${d['address']}'))
        .toList();
  }

  Future<void> requestPermissions() =>
      _methods.invokeMethod('requestPermissions');

  Future<bool> requestShizuku() async =>
      await _methods.invokeMethod('requestShizuku') as bool? ?? false;

  Future<void> openSettings(String kind) =>
      _methods.invokeMethod('openSettings', kind);

  Future<void> setRunning(bool on) =>
      _methods.invokeMethod('setRunning', on);

  Future<void> testDialog() => _methods.invokeMethod('testDialog');
}
