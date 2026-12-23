import 'package:flutter/services.dart';

class NativeBridge {
  static const MethodChannel _channel = MethodChannel('com.meowvd.studio/native');

  static Future<Map<String, dynamic>> getDeviceEnv() async {
    try {
      final res = await _channel.invokeMethod<Map<Object?, Object?>>('getDeviceEnv');
      if (res == null) return {'platform': 'other'};
      return res.map((k, v) => MapEntry(k.toString(), v));
    } catch (_) {
      return {'platform': 'other'};
    }
  }

  static Future<bool> startDaemonViaRoot({String listen = '127.0.0.1:18765'}) async {
    try {
      final res = await _channel.invokeMethod<Map<Object?, Object?>>(
        'startDaemonViaRoot',
        {'listen': listen},
      );
      return res?['ok'] == true;
    } catch (_) {
      return false;
    }
  }
}
