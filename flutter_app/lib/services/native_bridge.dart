import 'package:flutter/services.dart';

class NativeBridge {
  static const MethodChannel _channel = MethodChannel('com.meowvd.studio/native');

  static Map<String, dynamic> _toMap(dynamic res) {
    if (res is Map) {
      return res.map((k, v) => MapEntry(k.toString(), v));
    }
    return {};
  }

  static Future<Map<String, dynamic>> getDeviceEnv() async {
    try {
      final res = await _channel.invokeMethod<dynamic>('getDeviceEnv');
      final m = _toMap(res);
      return m.isEmpty ? {'platform': 'other'} : m;
    } catch (_) {
      return {'platform': 'other'};
    }
  }

  static Future<Map<String, dynamic>> getPrivilegeStatus() async {
    try {
      return _toMap(await _channel.invokeMethod<dynamic>('getPrivilegeStatus'));
    } catch (_) {
      return {'mode': 'none'};
    }
  }

  static Future<bool> requestShizukuPermission() async {
    try {
      return (await _channel.invokeMethod<bool>('requestShizukuPermission')) == true;
    } catch (_) {
      return false;
    }
  }

  static Future<Map<String, dynamic>> startDaemon({String listen = '127.0.0.1:18765'}) async {
    try {
      return _toMap(await _channel.invokeMethod<dynamic>('startDaemon', {'listen': listen}));
    } catch (e) {
      return {'ok': false, 'error': e.toString()};
    }
  }

  static Future<bool> startDaemonViaRoot({String listen = '127.0.0.1:18765'}) async {
    final res = await startDaemon(listen: listen);
    return res['ok'] == true;
  }

  static Future<Map<String, dynamic>> execPrivileged(String cmd) async {
    try {
      return _toMap(await _channel.invokeMethod<dynamic>('execPrivileged', {'cmd': cmd}));
    } catch (e) {
      return {'ok': false, 'error': e.toString()};
    }
  }

  static Future<bool> startForegroundService({String status = '内嵌 MCP 服务运行中 (127.0.0.1:8765)'}) async {
    try {
      return (await _channel.invokeMethod<bool>('startForegroundService', {'status': status})) == true;
    } catch (_) {
      return false;
    }
  }

  static Future<bool> stopForegroundService() async {
    try {
      return (await _channel.invokeMethod<bool>('stopForegroundService')) == true;
    } catch (_) {
      return false;
    }
  }

  static Future<Map<String, dynamic>> startCloudflared({
    String mode = 'quick',
    String targetUrl = 'http://127.0.0.1:8765',
    String token = '',
    String hostname = '',
    int metricsPort = 49312,
  }) async {
    try {
      return _toMap(await _channel.invokeMethod<dynamic>('startCloudflared', {
        'mode': mode,
        'targetUrl': targetUrl,
        'token': token,
        'hostname': hostname,
        'metricsPort': metricsPort,
      }));
    } catch (e) {
      return {'state': 'error', 'last_error': e.toString()};
    }
  }

  static Future<Map<String, dynamic>> stopCloudflared() async {
    try {
      return _toMap(await _channel.invokeMethod<dynamic>('stopCloudflared'));
    } catch (_) {
      return {'state': 'stopped', 'public_url': ''};
    }
  }

  static Future<Map<String, dynamic>> getCloudflaredStatus() async {
    try {
      return _toMap(await _channel.invokeMethod<dynamic>('getCloudflaredStatus'));
    } catch (_) {
      return {'state': 'stopped', 'public_url': ''};
    }
  }

  static Future<List<Map<String, dynamic>>> getHookEvents({
    String? packageName,
    String? kind,
    int limit = 80,
  }) async {
    try {
      final res = await _channel.invokeMethod<List<dynamic>>('getHookEvents', {
        'package': packageName,
        'kind': kind,
        'limit': limit,
      });
      if (res == null) return [];
      return res.map(_toMap).toList();
    } catch (_) {
      return [];
    }
  }

  static Future<bool> clearHookEvents() async {
    try {
      return (await _channel.invokeMethod<bool>('clearHookEvents')) == true;
    } catch (_) {
      return false;
    }
  }

  static Future<Map<String, dynamic>> probeHookEnv() async {
    try {
      return _toMap(await _channel.invokeMethod<dynamic>('probeHookEnv'));
    } catch (_) {
      return {'xposedEntryReady': false};
    }
  }
}
