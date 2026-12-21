import 'package:firebase_auth/firebase_auth.dart';
import 'package:flutter/material.dart';

import '../../data/auth_repository.dart';
import '../../data/fcm_service.dart';
import '../../data/geely_repository.dart';
import '../../data/models.dart';
import '../add_vehicle/add_vehicle_screen.dart';
import '../vehicle/vehicle_screen.dart';

class HomeScreen extends StatelessWidget {
  const HomeScreen(
      {super.key,
      required this.user,
      required this.repo,
      required this.auth,
      required this.fcm});

  final User user;
  final GeelyRepository repo;
  final AuthRepository auth;
  final FcmService fcm;

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('Meus veículos'),
        actions: [
          IconButton(
            icon: const Icon(Icons.logout),
            onPressed: () async {
              await fcm.detach(user);
              await auth.signOut();
            },
          ),
        ],
      ),
      floatingActionButton: FloatingActionButton(
        onPressed: () => Navigator.of(context).push(MaterialPageRoute(
          builder: (_) => AddVehicleScreen(repo: repo, fcm: fcm),
        )),
        child: const Icon(Icons.add),
      ),
      body: StreamBuilder<List<Vehicle>>(
        stream: repo.vehiclesOf(user.uid),
        builder: (context, snap) {
          final vehicles = snap.data ?? [];
          if (snap.connectionState == ConnectionState.waiting) {
            return const Center(child: CircularProgressIndicator());
          }
          if (vehicles.isEmpty) {
            return Center(
              child: Column(
                mainAxisAlignment: MainAxisAlignment.center,
                children: [
                  const Icon(Icons.directions_car_outlined,
                      size: 72, color: Colors.grey),
                  const SizedBox(height: 16),
                  Text('Nenhum veículo ainda',
                      style: Theme.of(context).textTheme.titleMedium),
                  const SizedBox(height: 8),
                  const Text('Toque em + para vincular sua conta Geely'),
                ],
              ),
            );
          }
          return ListView.builder(
            padding: const EdgeInsets.all(16),
            itemCount: vehicles.length,
            itemBuilder: (context, i) {
              final v = vehicles[i];
              final pct = v.status['chargeLevel'];
              final range = v.status['distanceToEmpty'];
              return Card(
                child: ListTile(
                  leading: Icon(
                    v.isLocked ? Icons.lock : Icons.lock_open,
                    color: v.isLocked ? Colors.green : Colors.orange,
                  ),
                  title: Text(v.nickname),
                  subtitle: Text([
                    if (pct != null) '$pct%',
                    if (range != null) '$range km',
                    if (v.status['isCharging']?.toString() == 'true')
                      'carregando',
                  ].join(' · ')),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.of(context).push(MaterialPageRoute(
                    builder: (_) => VehicleScreen(vehicle: v, repo: repo),
                  )),
                ),
              );
            },
          );
        },
      ),
    );
  }
}
