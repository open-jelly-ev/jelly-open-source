import 'dart:async';

import 'package:firebase_database/firebase_database.dart';
import 'package:flutter_webrtc/flutter_webrtc.dart';

import 'sentinel_repository.dart';

/// Sessão WebRTC com o carro — fluxo:
/// comando stream_start → offer em calls/{callId} → answer → ICE dos dois
/// lados via calls/{callId}/ice/{car,phone}; "connected" marca o sucesso.
class CarRtcSession {
  CarRtcSession(this._repo);

  final SentinelRepository _repo;

  RTCPeerConnection? _pc;
  RTCVideoRenderer renderer = RTCVideoRenderer();
  String? _callId;
  StreamSubscription<DatabaseEvent>? _answerSub;
  StreamSubscription<DatabaseEvent>? _iceSub;
  void Function(String msg)? onMsg;
  void Function()? onClosed;

  bool get active => _pc != null;
  String get callId => _callId ?? '';

  /// Inicia a chamada. [force] é obrigatório quando o carro está no 4G.
  /// Retorna true quando o ICE conecta (sinal `connected` gravado pelo carro).
  Future<bool> start({required bool force}) async {
    await renderer.initialize();
    final callId = _repo.ref('calls').push().key!;
    _callId = callId;
    // Se o processo morrer, o RTDB remove a chamada — sem nó órfão.
    unawaited(_repo.ref('calls/$callId').onDisconnect().remove());
    final ackFuture = _repo.sendCommand(
        {'type': 'stream_start', 'callId': callId, 'force': force});

    final extra = await _repo.extraIceServers();
    _pc = await createPeerConnection({
      'iceServers': [
        {'urls': 'stun:stun.l.google.com:19302'},
        ...extra,
      ],
    });
    final pc = _pc!;

    // Sem transceiver a offer não tem m-line de vídeo — ICE nunca roda.
    await pc.addTransceiver(
      kind: RTCRtpMediaType.RTCRtpMediaTypeVideo,
      init: RTCRtpTransceiverInit(direction: TransceiverDirection.RecvOnly),
    );
    pc.onTrack = (event) {
      if (event.streams.isNotEmpty) {
        renderer.srcObject = event.streams[0];
        onMsg?.call('stream ativo');
      }
    };
    pc.onIceCandidate = (c) {
      _repo.ref('calls/$callId/ice/phone').push().set(c.toMap());
    };
    pc.onConnectionState = (state) {
      if (state == RTCPeerConnectionState.RTCPeerConnectionStateFailed ||
          state == RTCPeerConnectionState.RTCPeerConnectionStateClosed) {
        stop(silent: true);
      }
    };

    _iceSub = _repo.ref('calls/$callId/ice/car').onChildAdded.listen((e) {
      final v = e.snapshot.value;
      if (v is Map && v['candidate'] != null && _pc != null) {
        _pc!.addCandidate(RTCIceCandidate(
          v['candidate'] as String,
          v['sdpMid'] as String?,
          (v['sdpMLineIndex'] as num?)?.toInt(),
        ));
      }
    });

    final offer = await pc.createOffer();
    await pc.setLocalDescription(offer);
    await _repo.ref('calls/$callId/offer')
        .set({'type': offer.type, 'sdp': offer.sdp,
              'ts': DateTime.now().millisecondsSinceEpoch});

    _answerSub = _repo.ref('calls/$callId/answer').onValue.listen((e) async {
      final v = e.snapshot.value;
      final pc = _pc;
      if (v is Map && pc != null) {
        final sig = await pc.getSignalingState();
        if (sig == RTCSignalingState.RTCSignalingStateHaveLocalOffer) {
          await pc.setRemoteDescription(RTCSessionDescription(
              v['sdp'] as String, v['type'] as String));
        }
      }
    });

    final ack = await ackFuture;
    if (ack['result'] != 'accepted') {
      onMsg?.call('stream negado: ${ack['detail'] ?? ack['result']}');
      await stop(silent: true);
      return false;
    }
    onMsg?.call('sessão aceita — negociando ICE…');

    // O carro grava calls/{callId}/connected = timestamp quando o ICE
    // estabelece — TURN/4G pode demorar, espera até 60s.
    final connRef = _repo.ref('calls/$callId/connected');
    await Future.any([
      connRef.onValue.firstWhere((e) => e.snapshot.value != null),
      Future.delayed(const Duration(seconds: 60)),
    ]);
    final state = await _pc?.getConnectionState();
    final ok = state == RTCPeerConnectionState.RTCPeerConnectionStateConnected;
    if (!ok) {
      onMsg?.call('ICE não conectou em 60s — sem TURN o 4G (CGNAT) falha');
      await stop(silent: true);
    }
    return ok;
  }

  Future<void> stop({bool silent = false}) async {
    final callId = _callId;
    _callId = null;
    if (callId != null) {
      // stream_stop é fire-and-forget — se o carro já caiu, não importa
      unawaited(_repo.ref('command').set({
        'id': DateTime.now().microsecondsSinceEpoch.toRadixString(36),
        'ts': DateTime.now().millisecondsSinceEpoch,
        'type': 'stream_stop',
        'callId': callId,
      }));
      unawaited(_repo.ref('calls/$callId').remove());
    }
    await _answerSub?.cancel();
    await _iceSub?.cancel();
    _answerSub = null;
    _iceSub = null;
    final pc = _pc;
    _pc = null;
    if (pc != null) {
      await pc.close();
    }
    renderer.srcObject = null;
    if (!silent) onMsg?.call('stream encerrado');
    onClosed?.call();
  }
}
