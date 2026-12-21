import 'package:firebase_auth/firebase_auth.dart';
import 'package:flutter/material.dart';

import 'data/auth_repository.dart';
import 'data/fcm_service.dart';
import 'data/geely_repository.dart';
import 'features/home/home_screen.dart';
import 'features/login/login_screen.dart';

class JellyApp extends StatefulWidget {
  const JellyApp({super.key});

  @override
  State<JellyApp> createState() => _JellyAppState();
}

class _JellyAppState extends State<JellyApp> {
  late final AuthRepository _auth;
  late final GeelyRepository _repo;
  late final FcmService _fcm;

  @override
  void initState() {
    super.initState();
    _auth = AuthRepository(FirebaseAuth.instance);
    _repo = GeelyRepository();
    _fcm = FcmService(_repo);
  }

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Jelly',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        brightness: Brightness.dark,
        colorScheme: ColorScheme.fromSeed(
          seedColor: const Color(0xFF4C8BF5),
          brightness: Brightness.dark,
        ),
        useMaterial3: true,
      ),
      home: StreamBuilder<User?>(
        stream: _auth.authState,
        builder: (context, snap) {
          final user = snap.data;
          if (snap.connectionState == ConnectionState.waiting) {
            return const Scaffold(
                body: Center(child: CircularProgressIndicator()));
          }
          if (user == null) return LoginScreen(auth: _auth);
          _fcm.attach(user);
          return HomeScreen(user: user, repo: _repo, auth: _auth, fcm: _fcm);
        },
      ),
    );
  }
}
