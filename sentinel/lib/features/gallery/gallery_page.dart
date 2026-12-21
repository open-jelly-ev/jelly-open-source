import 'dart:async';
import 'dart:io';

import 'package:flutter/material.dart'; // ignore: deprecated_member_use -- material_ui ainda não é a convenção do repo
import 'package:flutter_bloc/flutter_bloc.dart';
import 'package:intl/intl.dart';
import 'package:share_plus/share_plus.dart';

import '../../models.dart';
import '../live/live_cubit.dart';
import '../player/player_page.dart';
import 'gallery_cubits.dart';

/// Aba "Galeria": clips do carro (metadados+thumb via RTDB — funciona no 4G)
/// e clips já transferidos no storage do app.
class GalleryPage extends StatelessWidget {
  const GalleryPage({super.key});

  @override
  Widget build(BuildContext context) {
    return DefaultTabController(
      length: 2,
      child: Scaffold(
        appBar: AppBar(
          title: const Text('Galeria'),
          bottom: const TabBar(tabs: [
            Tab(text: 'No carro', icon: Icon(Icons.directions_car)),
            Tab(text: 'No celular', icon: Icon(Icons.phone_android)),
          ]),
        ),
        body: const TabBarView(children: [
          _RemoteTab(),
          _LocalTab(),
        ]),
      ),
    );
  }
}

// -------------------------------------------------------------- No carro

class _RemoteTab extends StatelessWidget {
  const _RemoteTab();

  @override
  Widget build(BuildContext context) {
    return BlocBuilder<RemoteGalleryCubit, RemoteGalleryState>(
      builder: (context, g) {
        final status = context.select((LiveCubit c) => c.state.status);
        if (g.loading) {
          return const Center(child: CircularProgressIndicator());
        }
        if (g.clips.isEmpty) {
          return const Center(
              child: Text('nenhum clip no carro\n(o índice sobe no heartbeat)',
                  textAlign: TextAlign.center));
        }
        final lanOk = status?.lanReachable ?? false;
        return Column(
          children: [
            if (g.incidents.isNotEmpty)
              _IncidentBanner(incident: g.incidents.first,
                  count: g.incidents.length),
            if (!lanOk)
              Container(
                width: double.infinity,
                color: Colors.amber.shade900,
                padding: const EdgeInsets.all(8),
                child: const Text(
                    'Lista e thumbs via nuvem — transferência de vídeo '
                    'só com carro e celular no mesmo WiFi',
                    textAlign: TextAlign.center,
                    style: TextStyle(fontSize: 12)),
              ),
            if (g.progress.isNotEmpty)
              Padding(
                padding: const EdgeInsets.all(8),
                child: Text(g.progress,
                    style: Theme.of(context).textTheme.bodySmall),
              ),
            Expanded(
              child: ListView.builder(
                itemCount: g.clips.length,
                itemBuilder: (context, i) =>
                    _RemoteTile(clip: g.clips[i], state: g),
              ),
            ),
            if (g.selected.isNotEmpty || g.transferring)
              _TransferBar(state: g, lanOk: lanOk),
          ],
        );
      },
    );
  }
}

class _IncidentBanner extends StatelessWidget {
  const _IncidentBanner({required this.incident, required this.count});

  final Incident incident;
  final int count;

  @override
  Widget build(BuildContext context) {
    final when = DateFormat('dd/MM HH:mm').format(incident.date);
    return Container(
      width: double.infinity,
      color: Colors.red.shade900,
      padding: const EdgeInsets.all(8),
      child: Text(
        'incidente detectado: ${incident.reason} às $when'
        '${count > 1 ? ' (+${count - 1} anteriores)' : ''}'
        ' — clips travados no carro',
        textAlign: TextAlign.center,
        style: const TextStyle(fontSize: 12),
      ),
    );
  }
}

class _RemoteTile extends StatefulWidget {
  const _RemoteTile({required this.clip, required this.state});

  final RemoteClip clip;
  final RemoteGalleryState state;

  @override
  State<_RemoteTile> createState() => _RemoteTileState();
}

class _RemoteTileState extends State<_RemoteTile> {
  @override
  void initState() {
    super.initState();
    if (widget.clip.thumb == null &&
        !widget.state.thumbs.containsKey(widget.clip.base)) {
      context.read<RemoteGalleryCubit>().fetchThumb(widget.clip.base);
    }
  }

  @override
  Widget build(BuildContext context) {
    final clip = widget.clip;
    final g = widget.state;
    final thumb = g.thumbs[clip.base] ?? clip.thumb;
    final transferred = g.transferred.contains(clip.sha256);
    final selected = g.selected.contains(clip.base);
    return ListTile(
      leading: Stack(
        children: [
          SizedBox(
            width: 96,
            height: 56,
            child: thumb != null
                ? Image.memory(thumb, fit: BoxFit.cover)
                : Container(
                    color: Colors.grey.shade900,
                    child: const Icon(Icons.videocam_off),
                  ),
          ),
          if (clip.locked)
            const Positioned(
                top: 2, left: 2,
                child: Icon(Icons.lock, size: 14, color: Colors.amber)),
        ],
      ),
      title: Text(DateFormat('dd/MM HH:mm:ss').format(clip.date),
          style: const TextStyle(fontSize: 14)),
      subtitle: Text(
        '${fmtBytes(clip.size)} • ${fmtDur(clip.durMs)}'
        '${clip.lat != null ? ' • GPS' : ''}',
        style: const TextStyle(fontSize: 12),
      ),
      trailing: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          if (transferred)
            const Padding(
              padding: EdgeInsets.only(right: 4),
              child: Icon(Icons.check_circle, color: Colors.green, size: 20),
            ),
          IconButton(
            icon: Icon(clip.locked ? Icons.lock : Icons.lock_open,
                size: 20, color: clip.locked ? Colors.amber : Colors.grey),
            tooltip: clip.locked ? 'Destravar' : 'Travar',
            onPressed: g.transferring
                ? null
                : () async {
                    final err = await context
                        .read<RemoteGalleryCubit>()
                        .setLocked(clip.base, !clip.locked);
                    if (!context.mounted) return;
                    if (err != null) {
                      ScaffoldMessenger.of(context)
                          .showSnackBar(SnackBar(content: Text(err)));
                    }
                  },
          ),
          Checkbox(
            value: selected,
            onChanged: g.transferring
                ? null
                : (_) => context
                    .read<RemoteGalleryCubit>()
                    .toggle(clip.base),
          ),
        ],
      ),
      onTap: g.transferring
          ? null
          : () => context.read<RemoteGalleryCubit>().toggle(clip.base),
    );
  }
}

class _TransferBar extends StatelessWidget {
  const _TransferBar({required this.state, required this.lanOk});

  final RemoteGalleryState state;
  final bool lanOk;

  @override
  Widget build(BuildContext context) {
    final cubit = context.read<RemoteGalleryCubit>();
    final status = context.read<LiveCubit>().state.status;
    return SafeArea(
      child: Padding(
        padding: const EdgeInsets.all(12),
        child: Row(
          children: [
            if (state.transferring) ...[
              const SizedBox(
                  width: 20, height: 20,
                  child: CircularProgressIndicator(strokeWidth: 2)),
              const SizedBox(width: 12),
              Expanded(
                child: Text(state.progress,
                    overflow: TextOverflow.ellipsis,
                    style: const TextStyle(fontSize: 12)),
              ),
              TextButton(
                  onPressed: cubit.cancelTransfer,
                  child: const Text('Cancelar')),
            ] else ...[
              Expanded(
                child: FilledButton.icon(
                  icon: const Icon(Icons.download),
                  label: Text('Transferir (${state.selected.length})'),
                  onPressed: lanOk
                      ? () async {
                          final err = status != null
                              ? await cubit.transferSelected(status)
                              : 'carro offline';
                          if (!context.mounted) return;
                          if (status != null) {
                            // registrou no LocalGallery — atualiza a aba
                            // "No celular" (parciais também entram)
                            unawaited(context
                                .read<LocalGalleryCubit>()
                                .load());
                          }
                          if (err != null) {
                            ScaffoldMessenger.of(context).showSnackBar(
                                SnackBar(content: Text(err)));
                          }
                        }
                      : null,
                ),
              ),
              IconButton(
                  onPressed: cubit.clearSelection,
                  icon: const Icon(Icons.clear)),
            ],
          ],
        ),
      ),
    );
  }
}

// ------------------------------------------------------------ No celular

class _LocalTab extends StatelessWidget {
  const _LocalTab();

  @override
  Widget build(BuildContext context) {
    return BlocBuilder<LocalGalleryCubit, LocalGalleryState>(
      builder: (context, g) {
        if (g.loading) {
          return const Center(child: CircularProgressIndicator());
        }
        if (g.items.isEmpty) {
          return const Center(
              child: Text('nada transferido ainda\n'
                  'selecione clips na aba "No carro" (WiFi)',
                  textAlign: TextAlign.center));
        }
        return RefreshIndicator(
          onRefresh: () => context.read<LocalGalleryCubit>().load(),
          child: ListView.builder(
            itemCount: g.items.length,
            itemBuilder: (context, i) => _LocalTile(clip: g.items[i]),
          ),
        );
      },
    );
  }
}

class _LocalTile extends StatelessWidget {
  const _LocalTile({required this.clip});

  final LocalClip clip;

  @override
  Widget build(BuildContext context) {
    final thumbPath = clip.thumbPath;
    return ListTile(
      leading: SizedBox(
        width: 96,
        height: 56,
        child: thumbPath != null
            ? Image.file(File(thumbPath), fit: BoxFit.cover)
            : Container(
                color: Colors.grey.shade900,
                child: const Icon(Icons.movie),
              ),
      ),
      title: Text(DateFormat('dd/MM HH:mm:ss').format(clip.date),
          style: const TextStyle(fontSize: 14)),
      subtitle: Text('${fmtBytes(clip.size)} • ${clip.file}',
          style: const TextStyle(fontSize: 12),
          overflow: TextOverflow.ellipsis),
      trailing: PopupMenuButton<String>(
        onSelected: (v) => _onAction(context, v),
        itemBuilder: (_) => const [
          PopupMenuItem(value: 'share', child: Text('Exportar')),
          PopupMenuItem(value: 'delete', child: Text('Apagar')),
        ],
      ),
      onTap: () => Navigator.push(
          context,
          MaterialPageRoute<void>(
              builder: (_) =>
                  PlayerPage(path: clip.path, title: clip.file))),
    );
  }

  void _onAction(BuildContext context, String action) {
    final cubit = context.read<LocalGalleryCubit>();
    if (action == 'share') {
      SharePlus.instance
          .share(ShareParams(files: [XFile(clip.path)], text: clip.file));
    } else if (action == 'delete') {
      showDialog<void>(
        context: context,
        builder: (d) => AlertDialog(
          title: const Text('Apagar clip?'),
          content: Text(clip.file),
          actions: [
            TextButton(
                onPressed: () => Navigator.pop(d),
                child: const Text('Cancelar')),
            FilledButton(
                onPressed: () {
                  Navigator.pop(d);
                  cubit.remove(clip.base);
                },
                child: const Text('Apagar')),
          ],
        ),
      );
    }
  }
}
