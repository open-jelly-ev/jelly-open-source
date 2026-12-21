import 'package:flutter/material.dart'; // ignore: deprecated_member_use -- material_ui ainda não é a convenção do repo
import 'package:flutter_bloc/flutter_bloc.dart';

import 'car_cubit.dart';

/// Aba "Carro": configura o companion — hotspot automático ao conectar o BT
/// do carro + roteador de áudio (pergunta antes de deixar o carro tocar).
class CarPage extends StatelessWidget {
  const CarPage({super.key});

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('Carro'),
        actions: [
          IconButton(
            icon: const Icon(Icons.refresh),
            onPressed: () => context.read<CarCubit>().refresh(),
          ),
        ],
      ),
      body: BlocBuilder<CarCubit, CarState>(
        builder: (context, s) {
          if (s.loading) {
            return const Center(child: CircularProgressIndicator());
          }
          if (!s.supported) {
            return const Center(
              child: Padding(
                padding: EdgeInsets.all(24),
                child: Text(
                  'O companion do carro (hotspot automático + roteador '
                  'de áudio) só funciona no app Android.',
                  textAlign: TextAlign.center,
                ),
              ),
            );
          }
          return ListView(
            padding: const EdgeInsets.all(16),
            children: [
              _StatusCard(s: s),
              const SizedBox(height: 16),
              _DeviceCard(s: s),
              const SizedBox(height: 16),
              _AutomationCard(s: s),
              const SizedBox(height: 16),
              _HotspotCard(s: s),
              const SizedBox(height: 16),
              _PermissionsCard(s: s),
            ],
          );
        },
      ),
    );
  }
}

class _Section extends StatelessWidget {
  const _Section({required this.title, required this.children});

  final String title;
  final List<Widget> children;

  @override
  Widget build(BuildContext context) {
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(title, style: Theme.of(context).textTheme.titleMedium),
            const SizedBox(height: 8),
            ...children,
          ],
        ),
      ),
    );
  }
}

class _StatusCard extends StatelessWidget {
  const _StatusCard({required this.s});
  final CarState s;

  @override
  Widget build(BuildContext context) {
    final cubit = context.read<CarCubit>();
    final running = s.status['running'] == true;
    final connected = s.status['carConnected'] == true;
    final hotspotOn = s.status['hotspotOn'] == true;
    final shizuku = s.status['shizukuGranted'] == true;
    return _Section(
      title: 'Status',
      children: [
        _line('Serviço', running ? 'ativo' : 'parado'),
        _line('Carro', connected ? 'conectado' : 'desconectado'),
        _line('Hotspot', hotspotOn ? 'ligado (${s.status['hotspotBackend']})' : 'desligado'),
        _line('Shizuku', shizuku ? 'autorizado' : 'não disponível'),
        const SizedBox(height: 8),
        Wrap(spacing: 8, children: [
          FilledButton.tonal(
            onPressed: () => cubit.setRunning(!running),
            child: Text(running ? 'Parar serviço' : 'Iniciar serviço'),
          ),
          OutlinedButton(
            onPressed: cubit.testDialog,
            child: const Text('Testar diálogo'),
          ),
        ]),
      ],
    );
  }
}

class _DeviceCard extends StatelessWidget {
  const _DeviceCard({required this.s});
  final CarState s;

  @override
  Widget build(BuildContext context) {
    final cubit = context.read<CarCubit>();
    return _Section(
      title: 'Dispositivo do carro',
      children: [
        if (s.devices.isEmpty)
          const Text('Nenhum dispositivo Bluetooth pareado.')
        else
          DropdownButtonFormField<String>(
            initialValue: s.devices.any((d) => d.address == s.carAddr)
                ? s.carAddr
                : null,
            decoration: const InputDecoration(labelText: 'Bluetooth do carro'),
            items: [
              for (final d in s.devices)
                DropdownMenuItem(value: d.address, child: Text(d.name)),
            ],
            onChanged: (v) {
              final d = s.devices.firstWhere((x) => x.address == v);
              cubit.setPref('car_addr', v);
              cubit.setPref('car_name', d.name);
            },
          ),
      ],
    );
  }
}

class _AutomationCard extends StatelessWidget {
  const _AutomationCard({required this.s});
  final CarState s;

  @override
  Widget build(BuildContext context) {
    final cubit = context.read<CarCubit>();
    return _Section(
      title: 'Automação',
      children: [
        SwitchListTile(
          title: const Text('Ligar hotspot ao conectar'),
          value: s.hotspotEnabled,
          onChanged: (v) => cubit.setPref('hotspot_enabled', v),
        ),
        SwitchListTile(
          title: const Text('Sempre perguntar sobre o áudio'),
          subtitle: const Text('Se desligado, roteia direto pro app padrão'),
          value: s.alwaysAsk,
          onChanged: (v) => cubit.setPref('always_ask', v),
        ),
        DropdownButtonFormField<String>(
          initialValue: s.defaultMusic,
          decoration: const InputDecoration(labelText: 'App de música padrão'),
          items: const [
            DropdownMenuItem(
                value: 'com.google.android.apps.youtube.music',
                child: Text('YouTube Music')),
            DropdownMenuItem(
                value: 'com.spotify.music', child: Text('Spotify')),
          ],
          onChanged: (v) => cubit.setPref('default_music', v),
        ),
      ],
    );
  }
}

class _HotspotCard extends StatelessWidget {
  const _HotspotCard({required this.s});
  final CarState s;

  @override
  Widget build(BuildContext context) {
    final shizuku = s.status['shizukuGranted'] == true;
    final localOn = s.status['hotspotBackend'] == 'local' &&
        s.status['hotspotOn'] == true;
    return _Section(
      title: 'Hotspot',
      children: [
        Text(shizuku
            ? 'Shizuku autorizado: o hotspot real do sistema é ligado '
                '(mesmo SSID/senha já salvos — a central conecta sozinha).'
            : 'Sem Shizuku o app só consegue um hotspot "local" com SSID/senha '
                'aleatórios — a central não reconecta sozinha. Instale o '
                'Shizuku pra ligar o hotspot de verdade.'),
        if (localOn) ...[
          const SizedBox(height: 8),
          _line('SSID', '${s.status['hotspotSsid']}'),
          _line('Senha', '${s.status['hotspotPass']}'),
        ],
      ],
    );
  }
}

class _PermissionsCard extends StatelessWidget {
  const _PermissionsCard({required this.s});
  final CarState s;

  @override
  Widget build(BuildContext context) {
    final cubit = context.read<CarCubit>();
    final perms = Map<String, dynamic>.from(
        s.status['perms'] as Map? ?? {});
    final notifAccess = s.status['notifAccess'] == true;
    final fsi = s.status['fullScreenIntent'] != false;
    return _Section(
      title: 'Permissões',
      children: [
        _perm('Bluetooth / notificações / Wi-Fi próximo',
            perms.values.every((v) => v == true),
            onTap: cubit.requestPermissions),
        _perm('Acesso a notificações (controlar apps de música)', notifAccess,
            onTap: () => cubit.openSettings('notifAccess')),
        _perm('Notificação em tela cheia (diálogo)', fsi,
            onTap: () => cubit.openSettings('fullScreen')),
        _perm('Shizuku (hotspot real + bloquear A2DP)',
            s.status['shizukuGranted'] == true,
            onTap: cubit.requestShizuku),
        const SizedBox(height: 8),
        Wrap(spacing: 8, children: [
          OutlinedButton(
            onPressed: () => cubit.openSettings('battery'),
            child: const Text('Bateria sem restrição'),
          ),
          OutlinedButton(
            onPressed: () => cubit.openSettings('app'),
            child: const Text('Info do app (autostart MIUI)'),
          ),
        ]),
      ],
    );
  }
}

Widget _line(String k, String v) => Padding(
      padding: const EdgeInsets.symmetric(vertical: 2),
      child: Row(children: [
        SizedBox(width: 120, child: Text(k)),
        Expanded(child: Text(v)),
      ]),
    );

Widget _perm(String label, bool ok, {required VoidCallback onTap}) => ListTile(
      dense: true,
      contentPadding: EdgeInsets.zero,
      leading: Icon(ok ? Icons.check_circle : Icons.error_outline,
          color: ok ? Colors.green : Colors.orange),
      title: Text(label),
      trailing: ok ? null : const Icon(Icons.open_in_new, size: 18),
      onTap: ok ? null : onTap,
    );
