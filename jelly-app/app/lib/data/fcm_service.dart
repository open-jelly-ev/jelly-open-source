import 'package:firebase_auth/firebase_auth.dart';
import 'package:firebase_messaging/firebase_messaging.dart';

import 'geely_repository.dart';

/// Vincula o token FCM do aparelho em cada conta Geely acessível.
class FcmService {
  FcmService(this._repo);

  final GeelyRepository _repo;
  String? _attachedUid;
  User? _user;
  String? _lastToken;

  Future<void> attach(User user) async {
    if (_attachedUid == user.uid) return;
    _attachedUid = user.uid;
    _user = user;

    final messaging = FirebaseMessaging.instance;
    await messaging.requestPermission();
    messaging.onRegistered.listen((token) {
      _lastToken = token;
      _registerAll(token);
    });
    await messaging.register();
  }

  /// Re-registra o token em todas as contas — chamar após vincular
  /// uma conta nova (verifyOtp) sem esperar refresh de token.
  Future<void> sync() async {
    final token = _lastToken;
    if (token != null) await _registerAll(token);
  }

  Future<void> _registerAll(String token) async {
    final user = _user;
    if (user == null) return;
    final accounts = await _repo.accountIdsOf(user.uid);
    for (final id in accounts) {
      await _repo.registerFcmToken(id, user.uid, token, user.email);
    }
  }

  /// Remove o token deste aparelho das contas do usuário (sign-out).
  Future<void> detach(User user) async {
    if (_attachedUid != user.uid) return;
    final accounts = await _repo.accountIdsOf(user.uid);
    for (final id in accounts) {
      await _repo.deleteFcmToken(id, user.uid);
    }
    _attachedUid = null;
    _user = null;
    _lastToken = null;
  }
}
