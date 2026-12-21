import 'dart:async';

import 'package:equatable/equatable.dart';
import 'package:flutter/foundation.dart'
    show defaultTargetPlatform, kIsWeb, TargetPlatform;
import 'package:flutter_bloc/flutter_bloc.dart';

import '../../data/car_bridge.dart';

class CarState extends Equatable {
  const CarState({
    this.loading = true,
    this.supported = true,
    this.devices = const [],
    this.prefs = const {},
    this.status = const {},
  });

  final bool loading;

  /// O companion é nativo Android — no web/desktop a aba só informa.
  final bool supported;
  final List<({String name, String address})> devices;
  final Map<String, dynamic> prefs;
  final Map<String, dynamic> status;

  String get carAddr => prefs['car_addr'] as String? ?? '';
  bool get hotspotEnabled => prefs['hotspot_enabled'] as bool? ?? true;
  bool get alwaysAsk => prefs['always_ask'] as bool? ?? true;
  String get defaultMusic =>
      prefs['default_music'] as String? ?? 'com.google.android.apps.youtube.music';
  int get timeoutS => prefs['dialog_timeout_s'] as int? ?? 20;

  CarState copyWith({
    bool? loading,
    bool? supported,
    List<({String name, String address})>? devices,
    Map<String, dynamic>? prefs,
    Map<String, dynamic>? status,
  }) =>
      CarState(
        loading: loading ?? this.loading,
        supported: supported ?? this.supported,
        devices: devices ?? this.devices,
        prefs: prefs ?? this.prefs,
        status: status ?? this.status,
      );

  @override
  List<Object?> get props => [loading, supported, devices, prefs, status];
}

/// Aba "Carro": preferências + status do serviço nativo de companion.
class CarCubit extends Cubit<CarState> {
  /// Só Android tem o companion nativo (MethodChannel não existe no web).
  static bool get _supported =>
      !kIsWeb && defaultTargetPlatform == TargetPlatform.android;

  CarCubit(this._bridge) : super(const CarState()) {
    if (_supported) {
      _sub = _bridge.events.listen((s) {
        if (!isClosed) emit(state.copyWith(status: s));
      }, onError: (_) {});
    }
  }

  final CarBridge _bridge;
  StreamSubscription? _sub;

  Future<void> load() async {
    // MethodChannel não existe fora do Android: marca como não suportado
    // em vez de ficar no loading eterno (o tab roda no build web também)
    if (!_supported) {
      emit(state.copyWith(loading: false, supported: false));
      return;
    }
    try {
      final devices = await _bridge.listBondedDevices();
      final prefs = await _bridge.getPrefs();
      final status = await _bridge.getState();
      if (isClosed) return;
      emit(state.copyWith(
          loading: false, devices: devices, prefs: prefs, status: status));
    } catch (_) {
      if (!isClosed) emit(state.copyWith(loading: false, supported: false));
    }
  }

  Future<void> refresh() => load();

  Future<void> setPref(String key, dynamic value) async {
    await _bridge.setPrefs({key: value});
    emit(state.copyWith(prefs: {...state.prefs, key: value}));
  }

  Future<void> requestPermissions() => _bridge.requestPermissions();
  Future<void> requestShizuku() => _bridge.requestShizuku();
  Future<void> openSettings(String kind) => _bridge.openSettings(kind);
  Future<void> setRunning(bool on) =>
      setPref('service_enabled', on).then((_) => _bridge.setRunning(on));
  Future<void> testDialog() => _bridge.testDialog();

  @override
  Future<void> close() {
    _sub?.cancel();
    return super.close();
  }
}
