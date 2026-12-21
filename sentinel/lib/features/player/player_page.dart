import 'dart:io';

import 'package:flutter/material.dart'; // ignore: deprecated_member_use -- material_ui ainda não é a convenção do repo
import 'package:video_player/video_player.dart';

/// Player do clip transferido (galeria local).
class PlayerPage extends StatefulWidget {
  const PlayerPage({required this.path, required this.title, super.key});

  final String path;
  final String title;

  @override
  State<PlayerPage> createState() => _PlayerPageState();
}

class _PlayerPageState extends State<PlayerPage> {
  late final VideoPlayerController _ctrl;
  String? _error;

  @override
  void initState() {
    super.initState();
    _ctrl = VideoPlayerController.file(File(widget.path))
      ..initialize().then((_) {
        if (mounted) {
          setState(() {});
          _ctrl.play();
        }
      }).catchError((Object e) {
        if (mounted) setState(() => _error = '$e');
      });
  }

  @override
  void dispose() {
    _ctrl.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: Text(widget.title)),
      body: Center(
        child: _error != null
            ? Text('erro: $_error')
            : _ctrl.value.isInitialized
                ? AspectRatio(
                    aspectRatio: _ctrl.value.aspectRatio,
                    child: VideoPlayer(_ctrl),
                  )
                : const CircularProgressIndicator(),
      ),
      floatingActionButton: _ctrl.value.isInitialized
          ? FloatingActionButton(
              onPressed: () => setState(
                  () => _ctrl.value.isPlaying ? _ctrl.pause() : _ctrl.play()),
              child: Icon(
                  _ctrl.value.isPlaying ? Icons.pause : Icons.play_arrow),
            )
          : null,
    );
  }
}
