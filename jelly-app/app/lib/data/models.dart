class Vehicle {
  final String vin;
  final String accountId;
  final String nickname;
  final String series;
  final String region;
  final List<String> memberUids;
  final Map<String, dynamic> status;
  final DateTime? lastPollAt;

  const Vehicle({
    required this.vin,
    required this.accountId,
    required this.nickname,
    required this.series,
    required this.region,
    required this.memberUids,
    required this.status,
    this.lastPollAt,
  });

  factory Vehicle.fromDoc(String vin, Map<String, dynamic> d) => Vehicle(
        vin: vin,
        accountId: d['accountId'] ?? '',
        nickname: d['nickname'] ?? 'Geely',
        series: d['series'] ?? '',
        region: d['region'] ?? '',
        memberUids: List<String>.from(d['memberUids'] ?? const []),
        status: Map<String, dynamic>.from(d['status'] ?? const {}),
        lastPollAt: (d['lastPollAt'] as dynamic)?.toDate(),
      );

  bool get isLocked {
    final locks = status['doorLockStatus'];
    if (locks is! Map || locks.isEmpty) return false;
    // E22H-G (evidência geely-connect, captura real): doorLockStatus*/
    // trunkLockStatus/centralLockingStatus andam juntos — '1'=travada
    // ('2' = double-lock em alguns trims), '0'=destravada. Travada só se
    // TODAS reportam travada; código desconhecido/ausente → destravada,
    // porque oferecer "Travar" quando na dúvida é ação inofensiva (no-op
    // num carro já travado) e o contrário destravaria por engano.
    return locks.values.every((v) => ['1', '2'].contains(v.toString()));
  }

  /// Coordenada em graus. A API manda arc-milisegundos (grau × 3.600.000);
  /// o formato é inferido pela magnitude — valores já dentro do range são
  /// graus (regra verificada no geely-connect; /1e6 foi descartado porque
  /// um arc-ms tropical cai dentro do range válido e enganava).
  static double? _coord(dynamic raw, double maxAbs) {
    final v = double.tryParse('$raw');
    if (v == null) return null;
    if (v.abs() <= maxAbs) return v;
    final c = v / 3600000.0;
    return c.abs() <= maxAbs ? c : null;
  }

  double? get latitude =>
      _coord((status['position'] as Map?)?['latitude'], 90.0);
  double? get longitude =>
      _coord((status['position'] as Map?)?['longitude'], 180.0);
  bool get positionTrusted =>
      '${(status['position'] as Map?)?['posCanBeTrusted']}' == 'true';
}

class GeelyAccount {
  final String id;
  final String geelyEmail;
  final String ownerUid;
  final List<String> memberUids;
  final String? status;

  const GeelyAccount({
    required this.id,
    required this.geelyEmail,
    required this.ownerUid,
    required this.memberUids,
    this.status,
  });

  factory GeelyAccount.fromDoc(String id, Map<String, dynamic> d) =>
      GeelyAccount(
        id: id,
        geelyEmail: d['geelyEmail'] ?? '',
        ownerUid: d['ownerUid'] ?? '',
        memberUids: List<String>.from(d['memberUids'] ?? const []),
        status: d['status'],
      );
}
