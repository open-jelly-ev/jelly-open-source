import 'dart:async';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:http/http.dart' as http;

/// Cliente HTTP do ClipHttpServer do carro (LAN apenas — no 4G/CGNAT o IP
/// privado simplesmente não responde, e o ping é o gate da transferência).
class ClipClient {
  ClipClient({required String localIp, required int port, required String carId})
      // Barra final obrigatória: sem ela resolve('ping') descarta o último
      // segmento e vira /c/ping → 404 → "carro inalcançável" fantasma.
      : base = Uri.parse('http://$localIp:$port/c/$carId/');

  final Uri base;
  final _client = http.Client();

  /// 200 rápido → carro alcançável nesta rede.
  Future<bool> ping({Duration timeout = const Duration(seconds: 2)}) async {
    try {
      final r = await _client.get(base.resolve('ping')).timeout(timeout);
      return r.statusCode == 200;
    } catch (_) {
      return false;
    }
  }

  /// Baixa o clip com progresso e devolve o sha256 do arquivo gravado,
  /// para conferir com clips/{base}/sha256 (checkmark da galeria).
  Future<String> download(
    String file,
    File dest, {
    void Function(int received, int total)? onProgress,
    bool Function()? shouldCancel,
  }) async {
    final req = http.Request('GET', base.resolve('clip/$file'));
    final res =
        await _client.send(req).timeout(const Duration(seconds: 10));
    if (res.statusCode != 200 && res.statusCode != 206) {
      throw HttpException('HTTP ${res.statusCode}', uri: req.url);
    }
    final total = res.contentLength ?? 0;
    final sink = dest.openWrite();
    var received = 0;
    try {
      await for (final chunk in res.stream) {
        if (shouldCancel?.call() == true) {
          throw const _Cancelled();
        }
        sink.add(chunk);
        received += chunk.length;
        onProgress?.call(received, total);
      }
    } finally {
      await sink.close();
    }
    final digest = await sha256.bind(dest.openRead()).first;
    return digest.toString();
  }
}

class _Cancelled implements Exception {
  const _Cancelled();
}
