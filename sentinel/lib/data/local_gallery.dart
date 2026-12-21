import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:path_provider/path_provider.dart';

import '../models.dart';

/// Galeria local: MP4s transferidos do carro + thumbs, no diretório de
/// documentos do app. O índice (index.json) guarda o sha256
/// remoto — é ele que gera o checkmark na galeria do carro.
class LocalGallery {
  static const _dirName = 'sentinel_gallery';

  Future<Directory> dir() async {
    final docs = await getApplicationDocumentsDirectory();
    final d = Directory('${docs.path}/$_dirName');
    if (!d.existsSync()) await d.create(recursive: true);
    return d;
  }

  Future<File> _indexFile() async =>
      File('${(await dir()).path}/index.json');

  Future<Map<String, LocalClip>> index() async {
    final f = await _indexFile();
    if (!f.existsSync()) return {};
    try {
      final v = jsonDecode(await f.readAsString());
      if (v is Map) {
        return v.map((k, e) => MapEntry(
            k as String, LocalClip.fromJson(e as Map<dynamic, dynamic>)));
      }
    } catch (_) {
      // índice corrompido — recomeça vazio (arquivos continuam no disco)
    }
    return {};
  }

  Future<void> _saveIndex(Map<String, LocalClip> idx) async {
    final f = await _indexFile();
    await f.writeAsString(jsonEncode(idx));
  }

  /// Hashes dos clips já transferidos → checkmark na galeria remota.
  Future<Set<String>> transferredHashes() async =>
      (await index()).values.map((e) => e.sha256).toSet();

  /// Caminho de destino do download (sem o arquivo existir ainda).
  Future<File> destFor(String file) async =>
      File('${(await dir()).path}/$file');

  Future<void> saveThumb(String base, Uint8List bytes) async {
    await File('${(await dir()).path}/thumb_$base.jpg').writeAsBytes(bytes);
  }

  Future<String?> thumbPath(String base) async {
    final p = '${(await dir()).path}/thumb_$base.jpg';
    return File(p).existsSync() ? p : null;
  }

  Future<void> register(LocalClip clip) async {
    final idx = await index();
    idx[clip.base] = clip;
    await _saveIndex(idx);
  }

  /// Remove o arquivo + thumb + entrada do índice.
  Future<void> remove(String base) async {
    final idx = await index();
    final clip = idx.remove(base);
    await _saveIndex(idx);
    if (clip != null) {
      final f = File(clip.path);
      if (f.existsSync()) await f.delete();
    }
    final thumb = await thumbPath(base);
    if (thumb != null) await File(thumb).delete();
  }

  /// Limpa entradas cujo arquivo sumiu do disco (apagado por fora).
  Future<List<LocalClip>> list() async {
    final idx = await index();
    final stale = <String>[];
    for (final e in idx.entries) {
      if (!File(e.value.path).existsSync()) stale.add(e.key);
    }
    if (stale.isNotEmpty) {
      for (final k in stale) {
        idx.remove(k);
      }
      await _saveIndex(idx);
    }
    final clips = idx.values.toList()..sort((a, b) => b.ts.compareTo(a.ts));
    return clips;
  }
}
