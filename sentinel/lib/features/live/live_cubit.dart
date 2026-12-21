import 'dart:async';
import 'dart:typed_data';

import 'package:equatable/equatable.dart';
import 'package:flutter_bloc/flutter_bloc.dart';
import 'package:flutter_webrtc/flutter_webrtc.dart';

import '../../data/rtc_service.dart';
import '../../data/sentinel_repository.dart';
import '../../models.dart';

class LiveState extends Equatable {
  const LiveState({
    this.status,
    this.frame,
    this.msg = '',
    this.busy = false,
    this.streaming = false,
  });

  final CarStatus? status;
  final Uint8List? frame;
  final String msg;
  final bool busy;
  final bool streaming;

  LiveState copyWith({
    CarStatus? status,
    Uint8List? frame,
    bool clearFrame = false,
    String? msg,
    bool? busy,
    bool? streaming,
  }) =>
      LiveState(
        status: status ?? this.status,
        frame: clearFrame ? null : (frame ?? this.frame),
        msg: msg ?? this.msg,
        busy: busy ?? this.busy,
        streaming: streaming ?? this.streaming,
      );

  @override
  List<Object?> get props => [status?.ts, status?.net, status?.streaming,
      status?.feedAlive, frame, msg, busy, streaming];
}

class LiveCubit extends Cubit<LiveState> {
  LiveCubit(this._repo, this._session) : super(const LiveState()) {
    _statusSub = _repo.statusStream().listen(
        (s) => emit(state.copyWith(status: s)),
        onError: (Object e) => emit(state.copyWith(msg: 'status: $e')));
    _session.onMsg = (m) {
      if (!isClosed) emit(state.copyWith(msg: m));
    };
    _session.onClosed = () {
      if (!isClosed) emit(state.copyWith(streaming: false, busy: false));
    };
  }

  final SentinelRepository _repo;
  final CarRtcSession _session;
  StreamSubscription<CarStatus?>? _statusSub;

  /// Renderer do RTCVideoView — o srcObject chega no onTrack da sessão.
  RTCVideoRenderer get renderer => _session.renderer;

  Future<void> requestFrame() async {
    if (state.busy || state.streaming) return;
    emit(state.copyWith(busy: true, msg: 'pedindo frame…'));
    try {
      final res = await _repo.sendCommand({'type': 'frame'});
      if (isClosed) return;
      if (res['result'] != 'ok') {
        emit(state.copyWith(
            busy: false, msg: 'frame falhou: ${res['detail'] ?? res['result']}'));
        return;
      }
      final frame = await _repo.latestFrame();
      if (frame != null) {
        emit(state.copyWith(
            busy: false, frame: frame, msg: 'frame recebido'));
      } else {
        emit(state.copyWith(busy: false, msg: 'ack ok mas frame vazio'));
      }
    } catch (e) {
      emit(state.copyWith(busy: false, msg: 'frame: $e'));
    }
  }

  Future<void> startStream({required bool force}) async {
    if (state.busy || state.streaming) return;
    emit(state.copyWith(busy: true, msg: 'abrindo chamada…'));
    try {
      final ok = await _session.start(force: force);
      if (isClosed) return;
      emit(state.copyWith(busy: false, streaming: ok,
          clearFrame: ok)); // vídeo ao vivo substitui o frame
    } catch (e) {
      emit(state.copyWith(busy: false, msg: 'stream: $e'));
      await _session.stop(silent: true);
    }
  }

  Future<void> stopStream() async {
    await _session.stop();
    emit(state.copyWith(streaming: false, busy: false));
  }

  @override
  Future<void> close() async {
    await _statusSub?.cancel();
    await _session.stop(silent: true);
    await _session.renderer.dispose();
    return super.close();
  }
}
