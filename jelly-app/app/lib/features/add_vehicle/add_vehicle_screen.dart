import 'package:flutter/material.dart';

import '../../data/fcm_service.dart';
import '../../data/geely_repository.dart';

/// Fluxo de vínculo: e-mail da conta Geely → OTP (recebido por e-mail)
/// → servidor resolve o captcha e provisiona o cert mTLS.
class AddVehicleScreen extends StatefulWidget {
  const AddVehicleScreen({super.key, required this.repo, required this.fcm});

  final GeelyRepository repo;
  final FcmService fcm;

  @override
  State<AddVehicleScreen> createState() => _AddVehicleScreenState();
}

class _AddVehicleScreenState extends State<AddVehicleScreen> {
  final _emailCtrl = TextEditingController();
  final _otpCtrl = TextEditingController();
  String? _challengeId;
  bool _busy = false;
  String? _error;

  Future<void> _requestOtp() async {
    setState(() {
      _busy = true;
      _error = null;
    });
    try {
      final id = await widget.repo.requestOtp(_emailCtrl.text.trim());
      setState(() => _challengeId = id);
    } catch (e) {
      setState(() => _error = _msg(e));
    } finally {
      setState(() => _busy = false);
    }
  }

  Future<void> _verify() async {
    setState(() {
      _busy = true;
      _error = null;
    });
    try {
      final r = await widget.repo.verifyOtp(_challengeId!, _otpCtrl.text.trim());
      // registra o token FCM na conta recém-vinculada
      await widget.fcm.sync();
      if (!mounted) return;
      final n = (r['vehicles'] as List?)?.length ?? 0;
      ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('$n veículo(s) vinculado(s)')));
      Navigator.of(context).pop();
    } catch (e) {
      setState(() => _error = _msg(e));
    } finally {
      setState(() => _busy = false);
    }
  }

  String _msg(Object e) => e
      .toString()
      .replaceAll(RegExp(r'^\[firebase_functions/[^]]+\]\s*'), '');

  @override
  void dispose() {
    _emailCtrl.dispose();
    _otpCtrl.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final otpStep = _challengeId != null;
    return Scaffold(
      appBar: AppBar(title: const Text('Adicionar veículo')),
      body: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text(
              otpStep
                  ? 'Enviamos um código para ${_emailCtrl.text.trim()}'
                  : 'Entre com o e-mail da sua conta Geely (o mesmo do app My Geely)',
              style: Theme.of(context).textTheme.bodyLarge,
            ),
            const SizedBox(height: 24),
            if (!otpStep)
              TextField(
                controller: _emailCtrl,
                keyboardType: TextInputType.emailAddress,
                autofillHints: const [AutofillHints.email],
                decoration: const InputDecoration(
                  labelText: 'E-mail Geely',
                  border: OutlineInputBorder(),
                ),
              )
            else
              TextField(
                controller: _otpCtrl,
                keyboardType: TextInputType.number,
                maxLength: 6,
                decoration: const InputDecoration(
                  labelText: 'Código (6 dígitos)',
                  border: OutlineInputBorder(),
                ),
              ),
            if (_error != null) ...[
              const SizedBox(height: 12),
              Text(_error!, style: TextStyle(color: Colors.red.shade300)),
            ],
            const SizedBox(height: 24),
            FilledButton(
              onPressed: _busy ? null : (otpStep ? _verify : _requestOtp),
              child: _busy
                  ? const SizedBox(
                      width: 20,
                      height: 20,
                      child: CircularProgressIndicator(strokeWidth: 2))
                  : Text(otpStep ? 'Vincular' : 'Enviar código'),
            ),
            if (otpStep)
              TextButton(
                onPressed: _busy
                    ? null
                    : () => setState(() {
                          _challengeId = null;
                          _otpCtrl.clear();
                          _error = null;
                        }),
                child: const Text('Voltar'),
              ),
          ],
        ),
      ),
    );
  }
}
