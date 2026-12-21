import 'package:flutter/material.dart';
import 'package:url_launcher/url_launcher.dart';

import '../../data/geely_repository.dart';
import '../../data/models.dart';

/// Tela do veículo — status + comandos TSP via backend.
/// Faz stream do doc `vehicles/{vin}` — o poller atualiza a tela sozinho.
class VehicleScreen extends StatefulWidget {
  const VehicleScreen({super.key, required this.vehicle, required this.repo});

  final Vehicle vehicle;
  final GeelyRepository repo;

  @override
  State<VehicleScreen> createState() => _VehicleScreenState();
}

class _VehicleScreenState extends State<VehicleScreen> {
  String? _busyAction;
  int _acTemp = 22;
  bool _acSynced = false;
  late Vehicle _v = widget.vehicle;

  Future<void> _cmd(String name, GeelyCommand cmd) async {
    if (_busyAction != null) return;
    setState(() => _busyAction = name);
    try {
      await widget.repo.sendCommand(_v.vin, cmd);
      if (mounted) {
        ScaffoldMessenger.of(context)
            .showSnackBar(SnackBar(content: Text('$name enviado')));
      }
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(SnackBar(
            content: Text('$name falhou: ${_msg(e)}'),
            backgroundColor: Colors.red.shade700));
      }
    } finally {
      if (mounted) setState(() => _busyAction = null);
    }
  }

  Future<void> _refresh() async {
    setState(() => _busyAction = 'refresh');
    try {
      await widget.repo.refreshStatus(_v.vin);
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context)
            .showSnackBar(SnackBar(content: Text(_msg(e))));
      }
    } finally {
      if (mounted) setState(() => _busyAction = null);
    }
  }

  String _msg(Object e) => e
      .toString()
      .replaceAll(RegExp(r'^\[firebase_functions/[^]]+\]\s*'), '');

  /// Com o AC ligado, mudar a temperatura já envia o novo setpoint
  /// (mesmo comportamento do app oficial: `start` + `rce`=&lt;temp&gt;).
  void _setTemp(int t, bool climateOn) {
    setState(() => _acTemp = t);
    if (climateOn) _cmd('ac', GeelyCommand.acStart(t));
  }

  Widget _action(String name, IconData icon, String label, GeelyCommand cmd) {
    final busy = _busyAction == name;
    return Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        IconButton.filledTonal(
          iconSize: 32,
          onPressed: _busyAction != null ? null : () => _cmd(name, cmd),
          icon: busy
              ? const SizedBox(
                  width: 20,
                  height: 20,
                  child: CircularProgressIndicator(strokeWidth: 2))
              : Icon(icon),
        ),
        Text(label, style: Theme.of(context).textTheme.labelSmall),
      ],
    );
  }

  @override
  Widget build(BuildContext context) {
    return StreamBuilder<Vehicle>(
      stream: widget.repo.vehicleStream(_v.vin),
      builder: (context, snap) {
        if (snap.hasData) _v = snap.data!;
        final v = _v;
        final s = v.status;
        final pct = s['chargeLevel'];
        final range = s['distanceToEmpty'];
        final odo = s['odometer'];
        final locked = v.isLocked;
        final charging = s['isCharging'] == true;
        final climate = s['preClimateActive'] == true;
        final setpoint = s['acSetpoint'];
        if (!_acSynced && setpoint is num) {
          _acSynced = true;
          _acTemp = setpoint.clamp(16, 30).toInt();
        }

        return Scaffold(
          appBar: AppBar(
            title: Text(v.nickname),
            actions: [
              IconButton(
                icon: _busyAction == 'refresh'
                    ? const SizedBox(
                        width: 20,
                        height: 20,
                        child: CircularProgressIndicator(strokeWidth: 2))
                    : const Icon(Icons.refresh),
                onPressed: _busyAction == null ? _refresh : null,
              ),
            ],
          ),
          body: ListView(
            padding: const EdgeInsets.all(16),
            children: [
              Card(
                child: Padding(
                  padding: const EdgeInsets.all(16),
                  child: Row(
                    mainAxisAlignment: MainAxisAlignment.spaceAround,
                    children: [
                      _stat(Icons.battery_charging_full,
                          pct != null ? '$pct%' : '—', 'Bateria'),
                      _stat(Icons.route,
                          range != null ? '$range km' : '—', 'Autonomia'),
                      _stat(Icons.speed, odo != null ? '$odo km' : '—',
                          'Odômetro'),
                    ],
                  ),
                ),
              ),
              if (charging)
                const Padding(
                  padding: EdgeInsets.only(top: 8),
                  child: Chip(
                      avatar: Icon(Icons.electric_bolt, size: 18),
                      label: Text('Carregando')),
                ),
              if (v.latitude != null && v.longitude != null)
                Padding(
                  padding: const EdgeInsets.only(top: 8),
                  child: Card(
                    child: ListTile(
                      dense: true,
                      leading: const Icon(Icons.location_on),
                      title: Text(
                          '${v.latitude!.toStringAsFixed(5)}, ${v.longitude!.toStringAsFixed(5)}'),
                      subtitle: Text(v.positionTrusted
                          ? 'Localização — tocar pra abrir no mapa'
                          : 'Localização (imprecisa) — tocar pra abrir'),
                      trailing: const Icon(Icons.open_in_new, size: 18),
                      onTap: () => launchUrl(
                        Uri.parse('https://www.google.com/maps/search/'
                            '?api=1&query=${v.latitude},${v.longitude}'),
                        mode: LaunchMode.externalApplication,
                      ),
                    ),
                  ),
                ),
              const SizedBox(height: 24),
              Wrap(
                alignment: WrapAlignment.spaceEvenly,
                spacing: 8,
                runSpacing: 16,
                children: [
                  _action(
                      'lock',
                      locked ? Icons.lock : Icons.lock_open,
                      locked ? 'Destravar' : 'Travar',
                      locked ? GeelyCommand.unlock : GeelyCommand.lock),
                  _action('find', Icons.campaign, 'Localizar',
                      GeelyCommand.findCar),
                  _action('trunk', Icons.luggage, 'Porta-malas',
                      GeelyCommand.trunk),
                  _action(
                      'frunk', Icons.car_repair, 'Frunk', GeelyCommand.frunk),
                ],
              ),
              const SizedBox(height: 24),
              Card(
                child: Padding(
                  padding: const EdgeInsets.all(16),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          const Icon(Icons.ac_unit),
                          const SizedBox(width: 8),
                          Text('Climatização',
                              style: Theme.of(context).textTheme.titleMedium),
                          const Spacer(),
                          if (climate)
                            const Chip(
                                label: Text('ligada'),
                                visualDensity: VisualDensity.compact),
                        ],
                      ),
                      Row(
                        children: [
                          IconButton(
                              onPressed: _acTemp > 16
                                  ? () => _setTemp(_acTemp - 1, climate)
                                  : null,
                              icon: const Icon(Icons.remove)),
                          Text('$_acTemp°C',
                              style:
                                  Theme.of(context).textTheme.headlineSmall),
                          IconButton(
                              onPressed: _acTemp < 30
                                  ? () => _setTemp(_acTemp + 1, climate)
                                  : null,
                              icon: const Icon(Icons.add)),
                          const Spacer(),
                          FilledButton.tonal(
                            onPressed: _busyAction == null
                                ? () =>
                                    _cmd('ac', GeelyCommand.acStart(_acTemp))
                                : null,
                            child: const Text('Ligar'),
                          ),
                          const SizedBox(width: 8),
                          FilledButton.tonal(
                            onPressed: _busyAction == null
                                ? () => _cmd(
                                    'acOff', GeelyCommand.acStop(_acTemp))
                                : null,
                            child: const Text('Desligar'),
                          ),
                        ],
                      ),
                    ],
                  ),
                ),
              ),
              const SizedBox(height: 16),
              Card(
                child: Padding(
                  padding: const EdgeInsets.all(16),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(children: [
                        const Icon(Icons.window),
                        const SizedBox(width: 8),
                        Text('Janelas',
                            style: Theme.of(context).textTheme.titleMedium),
                      ]),
                      const SizedBox(height: 12),
                      Row(
                        mainAxisAlignment: MainAxisAlignment.spaceEvenly,
                        children: [
                          TextButton(
                              onPressed: _busyAction == null
                                  ? () =>
                                      _cmd('vent', GeelyCommand.windowVent)
                                  : null,
                              child: const Text('Ventilar')),
                          TextButton(
                              onPressed: _busyAction == null
                                  ? () =>
                                      _cmd('wOpen', GeelyCommand.windowOpen)
                                  : null,
                              child: const Text('Abrir')),
                          TextButton(
                              onPressed: _busyAction == null
                                  ? () =>
                                      _cmd('wClose', GeelyCommand.windowClose)
                                  : null,
                              child: const Text('Fechar')),
                        ],
                      ),
                    ],
                  ),
                ),
              ),
              const SizedBox(height: 24),
              Center(
                child: Text(
                  v.lastPollAt != null
                      ? 'Atualizado ${TimeOfDay.fromDateTime(v.lastPollAt!.toLocal()).format(context)}'
                      : 'Sem status ainda',
                  style: Theme.of(context).textTheme.bodySmall,
                ),
              ),
            ],
          ),
        );
      },
    );
  }

  Widget _stat(IconData icon, String value, String label) => Column(
        children: [
          Icon(icon, size: 28),
          const SizedBox(height: 4),
          Text(value,
              style: const TextStyle(
                  fontSize: 18, fontWeight: FontWeight.bold)),
          Text(label,
              style: const TextStyle(fontSize: 12, color: Colors.grey)),
        ],
      );
}
