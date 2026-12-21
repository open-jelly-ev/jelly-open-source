import 'dart:async';
import 'dart:typed_data';

import 'package:equatable/equatable.dart';
import 'package:flutter_bloc/flutter_bloc.dart';

import '../../data/clip_client.dart';
import '../../data/local_gallery.dart';
import '../../data/sentinel_repository.dart';
import '../../models.dart';

// ------------------------------------------------------------ remota (carro)

class RemoteGalleryState extends Equatable {
  const RemoteGalleryState({
    this.clips = const [],
    this.thumbs = const {},
    this.selected = const {},
    this.transferred = const {},
    this.incidents = const [],
    this.transferring = false,
    this.progress = '',
    this.loading = true,
  });

  final List<RemoteClip> clips;
  final Map<String, Uint8List> thumbs;
  final Set<String> selected; // bases marcadas
  final Set<String> transferred; // sha256 já no celular → checkmark
  final List<Incident> incidents; // eventos de auto-lock do carro
  final bool transferring;
  final String progress;
  final bool loading;

  RemoteGalleryState copyWith({
    List<RemoteClip>? clips,
    Map<String, Uint8List>? thumbs,
    Set<String>? selected,
    Set<String>? transferred,
    List<Incident>? incidents,
    bool? transferring,
    String? progress,
    bool? loading,
  }) =>
      RemoteGalleryState(
        clips: clips ?? this.clips,
        thumbs: thumbs ?? this.thumbs,
        selected: selected ?? this.selected,
        transferred: transferred ?? this.transferred,
        incidents: incidents ?? this.incidents,
        transferring: transferring ?? this.transferring,
        progress: progress ?? this.progress,
        loading: loading ?? this.loading,
      );

  @override
  List<Object?> get props => [
        clips,
        thumbs,
        selected,
        transferred,
        incidents,
        transferring,
        progress,
        loading
      ];
}

class RemoteGalleryCubit extends Cubit<RemoteGalleryState> {
  RemoteGalleryCubit(this._repo, this._gallery)
      : super(const RemoteGalleryState()) {
    _clipSub = _repo.clipsStream().listen(
        (c) => emit(state.copyWith(clips: c, loading: false)),
        onError: (Object e) =>
            emit(state.copyWith(loading: false, progress: 'clips: $e')));
    _incidentSub = _repo.incidentsStream().listen(
        (i) => emit(state.copyWith(incidents: i)),
        onError: (_) {});
    unawaited(_reloadTransferred());
  }

  final SentinelRepository _repo;
  final LocalGallery _gallery;
  StreamSubscription<List<RemoteClip>>? _clipSub;
  StreamSubscription<List<Incident>>? _incidentSub;

  Future<void> _reloadTransferred() async {
    final hashes = await _gallery.transferredHashes();
    if (!isClosed) emit(state.copyWith(transferred: hashes));
  }

  /// Thumb lazy — só baixa quando o tile aparece (e cacheia em memória).
  Future<void> fetchThumb(String base) async {
    if (state.thumbs.containsKey(base)) return;
    final t = await _repo.thumb(base);
    if (t != null && !isClosed) {
      emit(state.copyWith(thumbs: {...state.thumbs, base: t}));
    }
  }

  void toggle(String base) {
    final s = {...state.selected};
    s.contains(base) ? s.remove(base) : s.add(base);
    emit(state.copyWith(selected: s));
  }

  /// Trava/destrava o clip no carro contra a rotação (comando RTDB —
  /// funciona inclusive no 4G). O novo estado volta sozinho por clipsStream
  /// quando o carro republica clips/{base}.locked. Erro ou null.
  Future<String?> setLocked(String base, bool locked) async {
    try {
      final ack = await _repo.sendCommand(
          {'type': 'clip_lock', 'base': base, 'locked': locked});
      if (ack['result'] != 'ok') {
        return 'clip_lock: ${ack['result']} ${ack['detail'] ?? ''}'.trim();
      }
      return null;
    } catch (e) {
      return 'clip_lock: $e';
    }
  }

  void clearSelection() => emit(state.copyWith(selected: {}));

  /// Transfere os selecionados pela LAN do carro. O caller (UI) só chama
  /// quando status.lanReachable — aqui o ping confirma de verdade.
  /// Retorna mensagem de erro ou null em sucesso/parcial.
  Future<String?> transferSelected(CarStatus status) async {
    if (state.transferring || state.selected.isEmpty) return null;
    if (status.localIp == null || status.httpPort <= 0) {
      return 'carro sem endereço LAN no status';
    }
    final client = ClipClient(
        localIp: status.localIp!, port: status.httpPort, carId: _repo.carId);
    emit(state.copyWith(transferring: true, progress: 'testando LAN…'));
    if (!await client.ping()) {
      emit(state.copyWith(
          transferring: false,
          progress: 'carro inalcançável nesta rede (transferência só no WiFi)'));
      return 'carro inalcançável';
    }
    final errors = <String>[];
    final todo =
        state.clips.where((c) => state.selected.contains(c.base)).toList();
    var done = 0;
    for (final clip in todo) {
      if (isClosed) return 'cancelado';
      try {
        emit(state.copyWith(
            progress: '${clip.file}  (${done + 1}/${todo.length})'));
        final dest = await _gallery.destFor(clip.file);
        final hash = await client.download(clip.file, dest, onProgress: (r, t) {
          if (!isClosed) {
            emit(state.copyWith(
                progress:
                    '${clip.file}  ${fmtBytes(r)}/${fmtBytes(t)}  (${done + 1}/${todo.length})'));
          }
        }, shouldCancel: () => isClosed || !state.transferring);
        if (clip.sha256.isNotEmpty && hash != clip.sha256) {
          await dest.delete();
          errors.add('${clip.file}: hash divergiu');
          continue;
        }
        final thumb = state.thumbs[clip.base] ?? await _repo.thumb(clip.base);
        String? thumbPath;
        if (thumb != null) {
          await _gallery.saveThumb(clip.base, thumb);
          thumbPath = await _gallery.thumbPath(clip.base);
        }
        await _gallery.register(LocalClip(
          base: clip.base,
          file: clip.file,
          path: dest.path,
          sha256: hash,
          size: clip.size,
          ts: clip.ts,
          downloadedAt: DateTime.now().millisecondsSinceEpoch,
          thumbPath: thumbPath,
        ));
        done++;
      } catch (e) {
        errors.add('${clip.file}: $e');
      }
    }
    if (isClosed) return 'cancelado';
    await _reloadTransferred();
    emit(state.copyWith(
        transferring: false,
        selected: {},
        progress: errors.isEmpty
            ? '$done clip(s) transferidos'
            : '$done ok, ${errors.length} falhas: ${errors.first}'));
    return errors.isEmpty ? null : errors.join('\n');
  }

  void cancelTransfer() => emit(state.copyWith(transferring: false));

  @override
  Future<void> close() async {
    await _clipSub?.cancel();
    await _incidentSub?.cancel();
    return super.close();
  }
}

// ------------------------------------------------------------- local (app)

class LocalGalleryState extends Equatable {
  const LocalGalleryState({this.items = const [], this.loading = true});

  final List<LocalClip> items;
  final bool loading;

  LocalGalleryState copyWith({List<LocalClip>? items, bool? loading}) =>
      LocalGalleryState(
          items: items ?? this.items, loading: loading ?? this.loading);

  @override
  List<Object?> get props => [items, loading];
}

class LocalGalleryCubit extends Cubit<LocalGalleryState> {
  LocalGalleryCubit(this._gallery) : super(const LocalGalleryState());

  final LocalGallery _gallery;

  Future<void> load() async {
    final items = await _gallery.list();
    if (!isClosed) emit(state.copyWith(items: items, loading: false));
  }

  Future<void> remove(String base) async {
    await _gallery.remove(base);
    await load();
  }
}
