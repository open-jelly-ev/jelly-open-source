import 'dart:async';
import 'dart:convert';
import 'dart:typed_data';

import 'package:firebase_database/firebase_database.dart';

import '../models.dart';

/// Acesso ao RTDB do sentinela.
///
/// Sem Auth: cars/{carId} é o bearer secret. Comandos vão em `command` e o
/// carro responde em `commandAck` com o mesmo id.
class SentinelRepository {
  SentinelRepository(this._db, this.carId);

  final FirebaseDatabase _db;
  final String carId;

  DatabaseReference _ref(String path) => _db.ref('cars/$carId/$path');

  DatabaseReference ref(String path) => _ref(path);

  Stream<CarStatus?> statusStream() => _ref('status').onValue
      .map((e) => CarStatus.fromMap(e.snapshot.value));

  /// Escreve o comando e espera o ack com o mesmo id (timeout 25s).
  Future<Map<String, dynamic>> sendCommand(Map<String, dynamic> cmd,
      {Duration timeout = const Duration(seconds: 25)}) async {
    final id = DateTime.now().microsecondsSinceEpoch.toRadixString(36);
    cmd['id'] = id;
    cmd['ts'] = DateTime.now().millisecondsSinceEpoch;
    final ackRef = _ref('commandAck');
    final completer = Completer<Map<String, dynamic>>();
    late StreamSubscription<DatabaseEvent> sub;
    sub = ackRef.onValue.listen((e) {
      final v = e.snapshot.value;
      if (v is Map && v['id'] == id) {
        completer.complete(v.cast<String, dynamic>());
      }
    });
    await _ref('command').set(cmd);
    try {
      return await completer.future
          .timeout(timeout, onTimeout: () => {'result': 'timeout'});
    } finally {
      await sub.cancel();
    }
  }

  Future<Uint8List?> latestFrame() async {
    final snap = await _ref('frames/latest').get();
    final v = snap.value;
    if (v is Map && v['b64'] is String) {
      return base64Decode(v['b64'] as String);
    }
    return null;
  }

  /// ICE servers extras (TURN) mantidos frescos pelo próprio carro.
  Future<List<Map<String, dynamic>>> extraIceServers() async {
    try {
      final snap = await _ref('config/ice').get();
      final v = snap.value;
      if (v is List) {
        return v.whereType<Map>().map((e) => e.cast<String, dynamic>()).toList();
      }
    } catch (_) {
      // opcional — STUN do Google já está na lista base
    }
    return const [];
  }

  /// cars/{carId}/clips — lista publicada pelo ClipIndex do carro.
  Stream<List<RemoteClip>> clipsStream() =>
      _ref('clips').onValue.map((e) {
        final v = e.snapshot.value;
        if (v is! Map) return const <RemoteClip>[];
        final clips = v.entries
            .where((en) => en.value is Map)
            .map((en) => RemoteClip.fromMap(
                en.key as String, en.value as Map<dynamic, dynamic>))
            .toList();
        clips.sort((a, b) => b.ts.compareTo(a.ts));
        return clips;
      });

  /// cars/{carId}/incidents — eventos de auto-lock publicados pelo carro.
  Stream<List<Incident>> incidentsStream() =>
      _ref('incidents').onValue.map((e) {
        final v = e.snapshot.value;
        if (v is! Map) return const <Incident>[];
        final list = v.entries
            .where((en) => en.value is Map)
            .map((en) => Incident.fromMap(en.value as Map<dynamic, dynamic>))
            .toList();
        list.sort((a, b) => b.ts.compareTo(a.ts));
        return list;
      });

  /// thumbs/{base} — JPEG 320px em b64, baixado sob demanda (funciona no 4G).
  Future<Uint8List?> thumb(String base) async {
    final snap = await _ref('thumbs/$base').get();
    final v = snap.value;
    if (v is Map && v['b64'] is String) {
      return base64Decode(v['b64'] as String);
    }
    return null;
  }
}
