import 'package:flutter/material.dart'; // ignore: deprecated_member_use -- material_ui ainda não é a convenção do repo
import 'package:flutter_bloc/flutter_bloc.dart';
import 'package:flutter_webrtc/flutter_webrtc.dart';
import 'package:intl/intl.dart';

import '../../models.dart';
import 'live_cubit.dart';

/// Aba "Ao vivo": status do carro, frame sob demanda e stream WebRTC
/// (WiFi direto; 4G passa pelo modal de aviso de dados → TURN).
class LivePage extends StatelessWidget {
  const LivePage({required this.carId, required this.onUnpair, super.key});

  final String carId;
  final VoidCallback onUnpair;

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('Sentinela'),
        actions: [
          Center(
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 8),
              child: Text('${carId.substring(0, 8)}…',
                  style: const TextStyle(fontFamily: 'monospace', fontSize: 12)),
            ),
          ),
          IconButton(
            icon: const Icon(Icons.link_off),
            tooltip: 'Desparear',
            onPressed: onUnpair,
          ),
        ],
      ),
      body: BlocBuilder<LiveCubit, LiveState>(
        builder: (context, state) {
          final st = state.status;
          final net = st?.net ?? 'offline';
          return Column(
            children: [
              _StatusRow(status: st),
              Expanded(child: _MediaArea(state: state)),
              Padding(
                padding: const EdgeInsets.symmetric(horizontal: 16),
                child: Text(state.msg,
                    style: Theme.of(context).textTheme.bodySmall,
                    textAlign: TextAlign.center),
              ),
              _Buttons(net: net, state: state),
              const SizedBox(height: 8),
            ],
          );
        },
      ),
    );
  }
}

class _StatusRow extends StatelessWidget {
  const _StatusRow({this.status});

  final CarStatus? status;

  @override
  Widget build(BuildContext context) {
    final st = status;
    final seen = st == null
        ? '—'
        : DateFormat.Hms()
            .format(DateTime.fromMillisecondsSinceEpoch(st.ts));
    return Padding(
      padding: const EdgeInsets.all(8),
      child: Wrap(
        spacing: 8,
        runSpacing: 4,
        alignment: WrapAlignment.center,
        children: [
          _pill('rede: ${st?.net ?? "…"}', st != null && st.net != 'offline'),
          _pill('feed', st?.feedAlive ?? false),
          _pill('streaming', st?.streaming ?? false),
          _pill('visto $seen', st?.online ?? false),
        ],
      ),
    );
  }

  Widget _pill(String label, bool on) => Container(
        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
        decoration: BoxDecoration(
          color: on ? Colors.green.shade800 : Colors.grey.shade800,
          borderRadius: BorderRadius.circular(12),
        ),
        child: Text(label, style: const TextStyle(fontSize: 12)),
      );
}

class _MediaArea extends StatelessWidget {
  const _MediaArea({required this.state});

  final LiveState state;

  @override
  Widget build(BuildContext context) {
    final cubit = context.read<LiveCubit>();
    Widget child;
    if (state.streaming) {
      child = RTCVideoView(cubit.renderer, objectFit:
          RTCVideoViewObjectFit.RTCVideoViewObjectFitContain);
    } else if (state.frame != null) {
      child = Image.memory(state.frame!, fit: BoxFit.contain);
    } else {
      child = const Center(
          child: Text('sem mídia — peça um frame ou abra o stream'));
    }
    return Container(
      margin: const EdgeInsets.all(8),
      color: Colors.black,
      child: SizedBox.expand(child: child),
    );
  }
}

class _Buttons extends StatelessWidget {
  const _Buttons({required this.net, required this.state});

  final String net;
  final LiveState state;

  @override
  Widget build(BuildContext context) {
    final cubit = context.read<LiveCubit>();
    final offline = net == 'offline';
    final cell = net == 'tbox' || net == 'cellular';
    return Padding(
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
      child: Row(
        children: [
          if (state.streaming)
            Expanded(
              child: FilledButton.tonalIcon(
                icon: const Icon(Icons.stop),
                label: const Text('Encerrar'),
                onPressed: cubit.stopStream,
              ),
            )
          else ...[
            Expanded(
              child: OutlinedButton.icon(
                icon: const Icon(Icons.photo_camera),
                label: const Text('Novo frame'),
                onPressed: offline || state.busy ? null : cubit.requestFrame,
              ),
            ),
            const SizedBox(width: 8),
            if (net == 'wifi')
              Expanded(
                child: FilledButton.icon(
                  icon: const Icon(Icons.play_arrow),
                  label: const Text('Ver ao vivo'),
                  onPressed: state.busy
                      ? null
                      : () => cubit.startStream(force: false),
                ),
              )
            else if (cell)
              Expanded(
                child: FilledButton.tonalIcon(
                  icon: const Icon(Icons.cell_tower),
                  label: const Text('Forçar (4G)'),
                  onPressed: state.busy ? null : () => _confirm4G(context),
                ),
              ),
          ],
        ],
      ),
    );
  }

  void _confirm4G(BuildContext context) {
    showDialog<void>(
      context: context,
      builder: (d) => AlertDialog(
        title: const Text('Stream via 4G'),
        content: const Text(
            'O carro está na rede celular — o stream vai consumir dados '
            'da cota do TBox (~1 Mbps). Continuar?'),
        actions: [
          TextButton(
              onPressed: () => Navigator.pop(d),
              child: const Text('Cancelar')),
          FilledButton(
              onPressed: () {
                Navigator.pop(d);
                context.read<LiveCubit>().startStream(force: true);
              },
              child: const Text('Assistir')),
        ],
      ),
    );
  }
}
