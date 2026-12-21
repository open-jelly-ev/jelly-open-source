import 'dart:typed_data';

/// cars/{carId}/status — heartbeat que o carro escreve a cada 30s.
class CarStatus {
  CarStatus({
    required this.net,
    required this.ts,
    required this.feedAlive,
    required this.streaming,
    this.localIp,
    this.httpPort = 0,
  });

  final String net; // 'wifi' | 'tbox' | 'cellular' | 'offline'
  final int ts;
  final bool feedAlive;
  final bool streaming;
  final String? localIp;
  final int httpPort;

  bool get online => DateTime.now().millisecondsSinceEpoch - ts < 90_000;
  bool get lanReachable => net == 'wifi' && localIp != null && httpPort > 0;

  static CarStatus? fromMap(Object? v) {
    if (v is! Map) return null;
    return CarStatus(
      net: v['net'] as String? ?? 'offline',
      ts: (v['ts'] as num?)?.toInt() ?? 0,
      feedAlive: v['feedAlive'] == true,
      streaming: v['streaming'] == true,
      localIp: v['localIp'] as String?,
      httpPort: (v['httpPort'] as num?)?.toInt() ?? 0,
    );
  }
}

/// cars/{carId}/clips/{base} — metadados do clip publicados pelo ClipIndex.
/// [base] é a chave RTDB (basename sem .mp4); [file] é o nome real no carro.
class RemoteClip {
  RemoteClip({
    required this.base,
    required this.file,
    required this.ts,
    required this.size,
    required this.sha256,
    required this.durMs,
    required this.locked,
    this.lat,
    this.lon,
    this.thumb,
  });

  final String base;
  final String file;
  final int ts;
  final int size;
  final String sha256;
  final int durMs;
  final bool locked;
  final double? lat;
  final double? lon;
  Uint8List? thumb; // preenchido lazy a partir de thumbs/{base}

  DateTime get date => DateTime.fromMillisecondsSinceEpoch(ts);

  static RemoteClip fromMap(String base, Map<dynamic, dynamic> v) {
    return RemoteClip(
      base: base,
      file: v['file'] as String? ?? '$base.mp4',
      ts: (v['ts'] as num?)?.toInt() ?? 0,
      size: (v['size'] as num?)?.toInt() ?? 0,
      sha256: v['sha256'] as String? ?? '',
      durMs: (v['durMs'] as num?)?.toInt() ?? 0,
      locked: v['locked'] == true,
      lat: (v['lat'] as num?)?.toDouble(),
      lon: (v['lon'] as num?)?.toDouble(),
    );
  }
}

/// cars/{carId}/incidents/{ts} — evento que disparou auto-lock no carro.
class Incident {
  Incident({required this.ts, required this.reason});

  final int ts;
  final String reason;

  DateTime get date => DateTime.fromMillisecondsSinceEpoch(ts);

  static Incident fromMap(Map<dynamic, dynamic> v) => Incident(
        ts: (v['ts'] as num?)?.toInt() ?? 0,
        reason: v['reason'] as String? ?? 'evento',
      );
}

/// Clip já transferido para o storage interno do app.
class LocalClip {
  LocalClip({
    required this.base,
    required this.file,
    required this.path,
    required this.sha256,
    required this.size,
    required this.ts,
    required this.downloadedAt,
    this.thumbPath,
  });

  final String base;
  final String file;
  final String path;
  final String sha256;
  final int size;
  final int ts;
  final int downloadedAt;
  final String? thumbPath;

  DateTime get date => DateTime.fromMillisecondsSinceEpoch(ts);

  Map<String, dynamic> toJson() => {
        'base': base,
        'file': file,
        'path': path,
        'sha256': sha256,
        'size': size,
        'ts': ts,
        'downloadedAt': downloadedAt,
        if (thumbPath != null) 'thumbPath': thumbPath,
      };

  static LocalClip fromJson(Map<dynamic, dynamic> v) => LocalClip(
        base: v['base'] as String,
        file: v['file'] as String,
        path: v['path'] as String,
        sha256: v['sha256'] as String? ?? '',
        size: (v['size'] as num?)?.toInt() ?? 0,
        ts: (v['ts'] as num?)?.toInt() ?? 0,
        downloadedAt: (v['downloadedAt'] as num?)?.toInt() ?? 0,
        thumbPath: v['thumbPath'] as String?,
      );
}

String fmtBytes(int bytes) {
  if (bytes < 1024) return '$bytes B';
  if (bytes < 1 << 20) return '${(bytes / 1024).toStringAsFixed(0)} KB';
  if (bytes < 1 << 30) return '${(bytes / (1 << 20)).toStringAsFixed(1)} MB';
  return '${(bytes / (1 << 30)).toStringAsFixed(2)} GB';
}

String fmtDur(int ms) {
  final s = ms ~/ 1000;
  return '${s ~/ 60}:${(s % 60).toString().padLeft(2, '0')}';
}
