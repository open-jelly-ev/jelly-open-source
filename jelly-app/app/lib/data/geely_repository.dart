import 'package:cloud_firestore/cloud_firestore.dart';
import 'package:cloud_functions/cloud_functions.dart';

import '../jelly_deploy.dart';

import 'models.dart';

/// Comandos TSP capturados do app oficial (dialeto NA/intl —
/// ver docs/geely-cloud/api.md).
class GeelyCommand {
  final String serviceId;
  final String command;
  final List<Map<String, String>> params;
  final int duration;
  final bool latest;

  const GeelyCommand(this.serviceId,
      {this.command = 'start',
      this.params = const [],
      this.duration = 60,
      this.latest = false});

  // ações — verificadas fisicamente no E22H-G:
  // trava/destrava usam o dialeto _2 (RDL/RDU 1.0 são aceitos mas não executam);
  // o resto é 1.0 como no capture do app oficial
  static const lock = GeelyCommand('RDL_2', params: [
    {'key': 'door', 'value': 'all'}
  ]);
  static const unlock = GeelyCommand('RDU_2', params: [
    {'key': 'door', 'value': 'all'}
  ]);
  static const findCar = GeelyCommand('RHL', params: [
    {'key': 'rhl', 'value': 'horn-light-flash'}
  ]);
  static const trunk = GeelyCommand('RTU');
  static const frunk = GeelyCommand('RLU', params: [
    {'key': 'operation', 'value': '1'},
    {'key': 'rlu.target', 'value': '1'}
  ]);
  static GeelyCommand acStart(int celsius) => GeelyCommand('RCE',
      params: [
        {'key': 'rce', 'value': '$celsius'}
      ]);
  static GeelyCommand acStop(int lastCelsius) => GeelyCommand('RCE',
      command: 'stop', params: [
        {'key': 'rce', 'value': '$lastCelsius'}
      ]);
  static const windowVent = GeelyCommand('RWS', params: [
    {'key': 'rws', 'value': 'ventilate'}
  ]);
  static const windowOpen = GeelyCommand('RWS', params: [
    {'key': 'rws', 'value': 'window'}
  ]);
  static const windowClose = GeelyCommand('RWS', command: 'stop', params: [
    {'key': 'rws', 'value': 'all'}
  ]);
}

class GeelyRepository {
  GeelyRepository({FirebaseFunctions? functions, FirebaseFirestore? db})
      : _fns = functions ??
            FirebaseFunctions.instanceFor(region: kJellyFunctionsRegion),
        _db = db ?? FirebaseFirestore.instance;

  final FirebaseFunctions _fns;
  final FirebaseFirestore _db;

  // ---- streams ----

  Stream<List<Vehicle>> vehiclesOf(String uid) => _db
      .collection('vehicles')
      .where('memberUids', arrayContains: uid)
      .snapshots()
      .map((s) =>
          s.docs.map((d) => Vehicle.fromDoc(d.id, d.data())).toList());

  Stream<Vehicle> vehicleStream(String vin) => _db
      .collection('vehicles')
      .doc(vin)
      .snapshots()
      .map((d) => Vehicle.fromDoc(d.id, d.data() ?? {}));

  Stream<GeelyAccount> account(String accountId) => _db
      .collection('geelyAccounts')
      .doc(accountId)
      .snapshots()
      .map((d) => GeelyAccount.fromDoc(d.id, d.data() ?? {}));

  // ---- OTP flow ----

  Future<String> requestOtp(String email, {String country = 'BR'}) async {
    final r = await _fns.httpsCallable('geely_request_otp').call({
      'email': email,
      'country': country,
    });
    return r.data['challengeId'] as String;
  }

  /// Retorna {accountId, vehicles:[{vin,nickname,...}]}.
  Future<Map<String, dynamic>> verifyOtp(String challengeId, String otp) async {
    final r = await _fns.httpsCallable('geely_verify_otp').call({
      'challengeId': challengeId,
      'otp': otp,
    });
    return Map<String, dynamic>.from(r.data);
  }

  // ---- comandos ----

  Future<void> sendCommand(String vin, GeelyCommand cmd) async {
    await _fns.httpsCallable('geely_command').call({
      'vin': vin,
      'serviceId': cmd.serviceId,
      'command': cmd.command,
      'params': cmd.params,
      'duration': cmd.duration,
      'latest': cmd.latest,
    });
  }

  Future<Map<String, dynamic>> refreshStatus(String vin) async {
    final r = await _fns.httpsCallable('geely_refresh').call({'vin': vin});
    return Map<String, dynamic>.from(r.data);
  }

  // ---- compartilhamento ----

  Future<void> share(String accountId, String email) async {
    await _fns.httpsCallable('geely_share').call({
      'accountId': accountId,
      'email': email,
    });
  }

  Future<void> unshare(String accountId, String uid) async {
    await _fns.httpsCallable('geely_unshare').call({
      'accountId': accountId,
      'uid': uid,
    });
  }

  // ---- FCM tokens ----

  Future<void> registerFcmToken(
      String accountId, String uid, String token, String? email) async {
    await _db
        .collection('geelyAccounts')
        .doc(accountId)
        .collection('fcmTokens')
        .doc(uid)
        .set({
      'token': token,
      'platform': 'android',
      'email': email,
      'updatedAt': FieldValue.serverTimestamp(),
    });
  }

  Future<void> deleteFcmToken(String accountId, String uid) async {
    await _db
        .collection('geelyAccounts')
        .doc(accountId)
        .collection('fcmTokens')
        .doc(uid)
        .delete();
  }

  Future<List<String>> accountIdsOf(String uid) async {
    final q = await _db
        .collection('geelyAccounts')
        .where('memberUids', arrayContains: uid)
        .get();
    return q.docs.map((d) => d.id).toList();
  }
}
