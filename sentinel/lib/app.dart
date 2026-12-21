import 'dart:async';

import 'package:firebase_core/firebase_core.dart';
import 'package:firebase_database/firebase_database.dart';
import 'package:flutter/material.dart'; // ignore: deprecated_member_use -- material_ui ainda não é a convenção do repo
import 'package:flutter_bloc/flutter_bloc.dart';

import 'data/car_bridge.dart';
import 'data/local_gallery.dart';
import 'data/rtc_service.dart';
import 'data/sentinel_repository.dart';
import 'features/car/car_cubit.dart';
import 'features/car/car_page.dart';
import 'features/gallery/gallery_cubits.dart';
import 'features/gallery/gallery_page.dart';
import 'features/live/live_cubit.dart';
import 'features/live/live_page.dart';
import 'firebase_options.dart';

/// Shell com as abas "Ao vivo" e "Galeria". Cria o repositório e a sessão
/// WebRTC uma vez por carId e alimenta os cubits.
class HomeShell extends StatefulWidget {
  const HomeShell({required this.carId, required this.onUnpair, super.key});

  final String carId;
  final VoidCallback onUnpair;

  @override
  State<HomeShell> createState() => _HomeShellState();
}

class _HomeShellState extends State<HomeShell> with WidgetsBindingObserver {
  late final SentinelRepository repo;
  late final CarRtcSession session;
  late final LocalGallery gallery;
  var _tab = 0;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    final db = FirebaseDatabase.instanceFor(
        app: Firebase.app(),
        databaseURL: DefaultFirebaseOptions.currentPlatform.databaseURL);
    repo = SentinelRepository(db, widget.carId);
    session = CarRtcSession(repo);
    gallery = LocalGallery();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    // App p/ background ou kill: encerra o stream enquanto o processo
    // ainda consegue enviar stream_stop — sem isso a sessão fica zumbi
    // no carro (e o stream continua queimando dados/bateria sem tela).
    if ((state == AppLifecycleState.paused ||
            state == AppLifecycleState.detached) &&
        session.active) {
      unawaited(session.stop(silent: true));
    }
  }

  @override
  Widget build(BuildContext context) {
    return MultiBlocProvider(
      providers: [
        BlocProvider(create: (_) => LiveCubit(repo, session)),
        BlocProvider(
            create: (_) => RemoteGalleryCubit(repo, gallery)),
        BlocProvider(
            create: (_) => LocalGalleryCubit(gallery)..load()),
        BlocProvider(create: (_) => CarCubit(CarBridge())..load()),
      ],
      child: Scaffold(
        body: IndexedStack(
          index: _tab,
          children: [
            LivePage(carId: widget.carId, onUnpair: widget.onUnpair),
            const GalleryPage(),
            const CarPage(),
          ],
        ),
        bottomNavigationBar: NavigationBar(
          selectedIndex: _tab,
          onDestinationSelected: (i) => setState(() => _tab = i),
          destinations: const [
            NavigationDestination(
                icon: Icon(Icons.videocam_outlined),
                selectedIcon: Icon(Icons.videocam),
                label: 'Ao vivo'),
            NavigationDestination(
                icon: Icon(Icons.photo_library_outlined),
                selectedIcon: Icon(Icons.photo_library),
                label: 'Galeria'),
            NavigationDestination(
                icon: Icon(Icons.directions_car_outlined),
                selectedIcon: Icon(Icons.directions_car),
                label: 'Carro'),
          ],
        ),
      ),
    );
  }
}
