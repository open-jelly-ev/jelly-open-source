import 'package:firebase_core/firebase_core.dart';
import 'package:flutter/material.dart'; // ignore: deprecated_member_use -- material_ui ainda não é a convenção do repo
import 'package:shared_preferences/shared_preferences.dart';

import 'app.dart';
import 'firebase_options.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  await Firebase.initializeApp(options: DefaultFirebaseOptions.currentPlatform);
  runApp(const SentinelApp());
}

/// Pareamento → shell com as duas abas. O carId é o bearer secret —
/// persistido em SharedPreferences após o primeiro pareamento.
class SentinelApp extends StatefulWidget {
  const SentinelApp({super.key});

  @override
  State<SentinelApp> createState() => _SentinelAppState();
}

class _SentinelAppState extends State<SentinelApp> {
  String? _carId;
  bool _loaded = false;

  @override
  void initState() {
    super.initState();
    SharedPreferences.getInstance().then((p) {
      setState(() {
        _carId = p.getString('car_id');
        _loaded = true;
      });
    });
  }

  Future<void> _setCarId(String? id) async {
    final prefs = await SharedPreferences.getInstance();
    if (id == null) {
      await prefs.remove('car_id');
    } else {
      await prefs.setString('car_id', id);
    }
    setState(() => _carId = id);
  }

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Jelly Sentinel',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        brightness: Brightness.dark,
        colorSchemeSeed: const Color(0xFF1E88E5),
        useMaterial3: true,
      ),
      home: !_loaded
          ? const Scaffold(body: Center(child: CircularProgressIndicator()))
          : _carId == null
              ? PairPage(onPaired: _setCarId)
              : HomeShell(carId: _carId!, onUnpair: () => _setCarId(null)),
    );
  }
}

/// Tela de pareamento: cola o carId exibido na tela do app do carro.
class PairPage extends StatefulWidget {
  const PairPage({required this.onPaired, super.key});

  final ValueChanged<String> onPaired;

  @override
  State<PairPage> createState() => _PairPageState();
}

class _PairPageState extends State<PairPage> {
  final _ctrl = TextEditingController();
  String? _error;

  void _pair() {
    final id = _ctrl.text.trim().toLowerCase();
    if (!RegExp(r'^[0-9a-f]{32}$').hasMatch(id)) {
      setState(() => _error = 'carId deve ter 32 dígitos hex');
      return;
    }
    widget.onPaired(id);
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Sentinela — parear')),
      body: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            const Text('Cole o carId exibido na lateral da tela do app '
                'de dashcam no carro.'),
            const SizedBox(height: 16),
            TextField(
              controller: _ctrl,
              decoration: InputDecoration(
                labelText: 'carId',
                hintText: '32 dígitos hex',
                errorText: _error,
                border: const OutlineInputBorder(),
              ),
              style: const TextStyle(fontFamily: 'monospace'),
              onSubmitted: (_) => _pair(),
            ),
            const SizedBox(height: 16),
            FilledButton(onPressed: _pair, child: const Text('Parear')),
          ],
        ),
      ),
    );
  }
}
