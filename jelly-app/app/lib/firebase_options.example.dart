// Template — copie para firebase_options.dart (gitignored) com as chaves do
// SEU projeto Firebase.
// Gerar: `flutterfire configure` ou
// `firebase apps:sdkconfig ANDROID <appId> --project <seu-projeto>`
import 'package:firebase_core/firebase_core.dart' show FirebaseOptions;
import 'package:flutter/foundation.dart'
    show defaultTargetPlatform, kIsWeb, TargetPlatform;

class DefaultFirebaseOptions {
  static FirebaseOptions get currentPlatform {
    if (kIsWeb) {
      throw UnsupportedError('jelly_app é Android-only por enquanto');
    }
    switch (defaultTargetPlatform) {
      case TargetPlatform.android:
        return android;
      default:
        throw UnsupportedError(
            'DefaultFirebaseOptions não configurado para esta plataforma');
    }
  }

  static const FirebaseOptions android = FirebaseOptions(
    apiKey: 'YOUR_API_KEY',
    appId: 'YOUR_ANDROID_APP_ID',
    messagingSenderId: 'YOUR_SENDER_ID',
    projectId: 'your-firebase-project',
    databaseURL: 'https://your-firebase-project-default-rtdb.firebaseio.com',
    storageBucket: 'your-firebase-project.firebasestorage.app',
  );
}
