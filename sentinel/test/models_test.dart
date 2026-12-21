import 'package:jelly_sentinel/data/clip_client.dart';
import 'package:jelly_sentinel/models.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  test('CarStatus parseia mapa do RTDB', () {
    final st = CarStatus.fromMap({
      'net': 'wifi',
      'ts': DateTime.now().millisecondsSinceEpoch,
      'feedAlive': true,
      'streaming': false,
      'localIp': '192.0.2.10',
      'httpPort': 8765,
    });
    expect(st, isNotNull);
    expect(st!.net, 'wifi');
    expect(st.lanReachable, isTrue);
    expect(st.online, isTrue);
  });

  test('RemoteClip parseia entrada do ClipIndex', () {
    final c = RemoteClip.fromMap('jellycam_20250101_120000', {
      'file': 'jellycam_20250101_120000.mp4',
      'ts': 1735732800000,
      'size': 1000000,
      'sha256': 'abc',
      'durMs': 180000,
      'lat': -23.5,
      'lon': -46.6,
    });
    expect(c.file, endsWith('.mp4'));
    expect(c.lat, -23.5);
    expect(c.locked, isFalse);
  });

  test('ClipClient monta URLs sob /c/{carId}/', () {
    final c = ClipClient(localIp: '192.0.2.10', port: 8765, carId: 'aa');
    expect(c.base.resolve('ping').toString(),
        'http://192.0.2.10:8765/c/aa/ping');
    expect(c.base.resolve('clip/jellycam_x.mp4').toString(),
        'http://192.0.2.10:8765/c/aa/clip/jellycam_x.mp4');
  });

  test('fmtBytes/fmtDur', () {
    expect(fmtBytes(500), '500 B');
    expect(fmtBytes(5 * 1024 * 1024), '5.0 MB');
    expect(fmtDur(183000), '3:03');
  });
}
