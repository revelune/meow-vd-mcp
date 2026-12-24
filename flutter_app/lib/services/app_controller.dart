import 'dart:async';
import 'dart:convert';
import 'dart:typed_data';

import 'package:flutter/material.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:web_socket_channel/web_socket_channel.dart';

import '../models/models.dart';
import 'api_client.dart';
import 'local_mcp_server.dart';
import 'native_bridge.dart';
import 'tunnel_info_collector.dart';

class AppController extends ChangeNotifier {
  static const _prefUrl = 'meow_server_url';
  static const _prefToken = 'meow_bearer_token';
  static const _prefDark = 'meow_dark_mode';

  final ApiClient api = ApiClient(baseUrl: 'http://127.0.0.1:8765', token: '');
  final LocalMcpServer localServer = LocalMcpServer();

  bool darkMode = true;
  bool connected = false;
  bool standaloneMode = false;
  bool wsLive = false;
  String? lastError;

  // Virtual display state
  Uint8List? latestFrame;
  bool streaming = true;
  bool inputUnlocked = true;
  int fps = 6;
  int quality = 70;
  int rotation = 0;
  bool screenOff = false;
  String driverName = '--';
  Map<String, dynamic> diagnostics = {};
  List<AppItem> apps = [];

  // Approvals & Audit & Tunnel & Hooks
  int pendingApprovals = 0;
  List<ApprovalItem> approvals = [];
  List<SessionGrant> sessionGrants = [];
  List<AuditEntry> auditEntries = [];
  TunnelStatus tunnel = const TunnelStatus(state: 'stopped', mode: 'quick', publicUrl: '');
  TunnelFastSnapshot? fastSnapshot;
  List<Map<String, dynamic>> hookEvents = [];
  Map<String, dynamic> hookEnv = {};
  Map<String, dynamic> sysInfo = {};
  Map<String, dynamic> androidEnv = {};

  WebSocketChannel? _ws;
  StreamSubscription<dynamic>? _wsSub;
  Timer? _reconnectTimer;

  Future<void> init() async {
    final prefs = await SharedPreferences.getInstance();
    api.baseUrl = prefs.getString(_prefUrl) ?? 'http://127.0.0.1:8765';
    api.token = prefs.getString(_prefToken) ?? '';
    darkMode = prefs.getBool(_prefDark) ?? true;
    androidEnv = await NativeBridge.getDeviceEnv();
    notifyListeners();

    if (api.token.isNotEmpty) {
      await connect(api.baseUrl, api.token, save: false);
    }
  }

  Future<void> refreshAndroidEnv() async {
    androidEnv = await NativeBridge.getDeviceEnv();
    notifyListeners();
  }

  Future<bool> requestShizukuPermission() async {
    final ok = await NativeBridge.requestShizukuPermission();
    await Future<void>.delayed(const Duration(milliseconds: 500));
    await refreshAndroidEnv();
    return ok;
  }

  Future<bool> startStandaloneMode() async {
    lastError = null;
    notifyListeners();
    try {
      final prefs = await SharedPreferences.getInstance();
      final tok = api.token.isNotEmpty ? api.token : LocalMcpServer.generateToken();
      await NativeBridge.startForegroundService();
      await localServer.start(bearerToken: tok, bindPort: 8765);
      standaloneMode = true;
      await prefs.setString(_prefUrl, localServer.baseUrl);
      await prefs.setString(_prefToken, localServer.token);
      final ok = await connect(localServer.baseUrl, localServer.token, save: true);
      if (ok) {
        await Future.wait([refreshHookEvents(), collectFastTunnelInfo()]);
      }
      return ok;
    } catch (e) {
      lastError = '独立模式启动失败: $e';
      notifyListeners();
      return false;
    }
  }

  Future<void> toggleTheme() async {
    darkMode = !darkMode;
    notifyListeners();
    final prefs = await SharedPreferences.getInstance();
    await prefs.setBool(_prefDark, darkMode);
  }

  Future<bool> connect(String url, String token, {bool save = true}) async {
    api.baseUrl = url.trim().replaceAll(RegExp(r'/+$'), '');
    api.token = token.trim();
    lastError = null;
    notifyListeners();

    try {
      final info = await api.getJson('/api/system/info');
      sysInfo = info;
      connected = true;
      driverName = (info['display']?['driver'] ?? 'unknown').toString();
      pendingApprovals = (info['pending_approvals'] as num?)?.toInt() ?? 0;
      if (info['tunnel'] is Map<String, dynamic>) {
        tunnel = TunnelStatus.fromJson(info['tunnel'] as Map<String, dynamic>);
      }
      if (save) {
        final prefs = await SharedPreferences.getInstance();
        await prefs.setString(_prefUrl, api.baseUrl);
        await prefs.setString(_prefToken, api.token);
      }
      notifyListeners();
      _connectWs();
      await Future.wait([refreshDiagnostics(), refreshApps(), refreshApprovals(), refreshAudit()]);
      return true;
    } catch (e) {
      connected = false;
      lastError = e.toString();
      notifyListeners();
      return false;
    }
  }

  void disconnect() {
    _reconnectTimer?.cancel();
    _wsSub?.cancel();
    _ws?.sink.close();
    _ws = null;
    wsLive = false;
    connected = false;
    notifyListeners();
  }

  void _connectWs() {
    _reconnectTimer?.cancel();
    _wsSub?.cancel();
    _ws?.sink.close();
    if (!connected || api.token.isEmpty) return;

    try {
      final channel = WebSocketChannel.connect(api.wsControlUri());
      _ws = channel;
      wsLive = true;
      notifyListeners();

      sendWs({'type': 'stream_config', 'enabled': streaming, 'fps': fps, 'quality': quality});

      _wsSub = channel.stream.listen(
        (event) {
          if (event is Uint8List) {
            latestFrame = event;
            notifyListeners();
          } else if (event is List<int>) {
            latestFrame = Uint8List.fromList(event);
            notifyListeners();
          } else if (event is String) {
            _handleWsJson(event);
          }
        },
        onError: (_) => _scheduleReconnect(),
        onDone: _scheduleReconnect,
      );
    } catch (_) {
      _scheduleReconnect();
    }
  }

  void _scheduleReconnect() {
    wsLive = false;
    notifyListeners();
    if (!connected) return;
    _reconnectTimer?.cancel();
    _reconnectTimer = Timer(const Duration(seconds: 3), _connectWs);
  }

  void _handleWsJson(String text) {
    try {
      final msg = jsonDecode(text);
      if (msg is! Map<String, dynamic>) return;
      final type = msg['type'];
      if (type == 'hello') {
        pendingApprovals = (msg['pending_count'] as num?)?.toInt() ?? pendingApprovals;
        if (msg['tunnel'] is Map<String, dynamic>) {
          tunnel = TunnelStatus.fromJson(msg['tunnel'] as Map<String, dynamic>);
        }
        notifyListeners();
      } else if (type == 'approval_event') {
        pendingApprovals = (msg['pending_count'] as num?)?.toInt() ?? pendingApprovals;
        refreshApprovals();
      } else if (type == 'audit_event' && msg['entry'] is Map<String, dynamic>) {
        auditEntries.insert(0, AuditEntry.fromJson(msg['entry'] as Map<String, dynamic>));
        if (auditEntries.length > 100) auditEntries.removeLast();
        notifyListeners();
      } else if (type == 'tunnel_status' && msg['data'] is Map<String, dynamic>) {
        tunnel = TunnelStatus.fromJson(msg['data'] as Map<String, dynamic>);
        notifyListeners();
      }
    } catch (_) {}
  }

  void sendWs(Map<String, dynamic> payload) {
    try {
      _ws?.sink.add(jsonEncode(payload));
    } catch (_) {}
  }

  void setStreaming(bool enabled) {
    streaming = enabled;
    sendWs({'type': 'stream_config', 'enabled': enabled});
    notifyListeners();
  }

  void setInputUnlocked(bool unlocked) {
    inputUnlocked = unlocked;
    notifyListeners();
  }

  void setStreamQuality({int? newFps, int? newQuality}) {
    if (newFps != null) fps = newFps;
    if (newQuality != null) quality = newQuality;
    sendWs({'type': 'stream_config', 'fps': fps, 'quality': quality});
    notifyListeners();
  }

  Future<void> captureSnapshot() async {
    final bytes = await api.getBytes('/api/display/screenshot?quality=$quality');
    latestFrame = Uint8List.fromList(bytes);
    notifyListeners();
  }

  Future<void> rotateDisplay() async {
    rotation = (rotation + 90) % 360;
    await api.postJson('/api/display/mode', {'rotation': rotation});
    notifyListeners();
  }

  Future<void> toggleScreenOff() async {
    screenOff = !screenOff;
    await api.postJson('/api/display/mode', {'screen_off': screenOff});
    notifyListeners();
  }

  Future<void> refreshSystemInfo() async {
    final info = await api.getJson('/api/system/info');
    sysInfo = info;
    driverName = (info['display']?['driver'] ?? driverName).toString();
    pendingApprovals = (info['pending_approvals'] as num?)?.toInt() ?? pendingApprovals;
    if (info['tunnel'] is Map<String, dynamic>) {
      tunnel = TunnelStatus.fromJson(info['tunnel'] as Map<String, dynamic>);
    }
    notifyListeners();
  }

  Future<void> refreshDiagnostics() async {
    diagnostics = await api.getJson('/api/display/diagnostics');
    driverName = (diagnostics['driver'] ?? driverName).toString();
    notifyListeners();
  }

  Future<void> refreshApps({String query = ''}) async {
    final q = query.trim().isEmpty ? '' : '?query=${Uri.encodeQueryComponent(query.trim())}';
    final data = await api.getJson('/api/display/apps$q');
    final raw = (data['apps'] as List?) ?? [];
    apps = raw.whereType<Map<String, dynamic>>().map(AppItem.fromJson).toList();
    notifyListeners();
  }

  Future<void> launchApp(String packageName) async {
    await api.postJson('/api/display/launch', {'package_name': packageName});
  }

  Future<void> refreshApprovals({String statusFilter = ''}) async {
    final q = statusFilter.isEmpty ? '' : '?status=$statusFilter';
    final data = await api.getJson('/api/approvals$q');
    pendingApprovals = (data['pending_count'] as num?)?.toInt() ?? 0;
    approvals = ((data['items'] as List?) ?? [])
        .whereType<Map<String, dynamic>>()
        .map(ApprovalItem.fromJson)
        .toList();
    sessionGrants = ((data['session_grants'] as List?) ?? [])
        .whereType<Map<String, dynamic>>()
        .map(SessionGrant.fromJson)
        .toList();
    notifyListeners();
  }

  Future<void> decideApproval(String id, String decision) async {
    await api.postJson('/api/approvals/$id/decide', {'decision': decision});
    await refreshApprovals();
  }

  Future<void> revokeSessionGrants({String? directory}) async {
    final q = directory == null ? '' : '?directory=${Uri.encodeQueryComponent(directory)}';
    await api.deleteJson('/api/approvals/grants$q');
    await refreshApprovals();
  }

  Future<void> refreshAudit() async {
    final data = await api.getJson('/api/audit?limit=80');
    auditEntries = ((data['entries'] as List?) ?? [])
        .whereType<Map<String, dynamic>>()
        .map(AuditEntry.fromJson)
        .toList();
    notifyListeners();
  }

  Future<void> startTunnel({required String mode, String token = '', String hostname = ''}) async {
    final res = await api.postJson('/api/tunnel/start', {
      'mode': mode,
      'token': token,
      'hostname': hostname,
    });
    tunnel = TunnelStatus.fromJson(res);
    notifyListeners();
    // Poll up to 8s (250ms steps) for quicktunnel URL discovery
    for (var i = 0; i < 16; i++) {
      await Future<void>.delayed(const Duration(milliseconds: 500));
      await collectFastTunnelInfo();
      if (fastSnapshot != null && fastSnapshot!.publicUrl.isNotEmpty) {
        tunnel = TunnelStatus(
          state: 'running',
          mode: mode,
          publicUrl: fastSnapshot!.publicUrl,
          lastError: tunnel.lastError,
        );
        notifyListeners();
        break;
      }
    }
    await refreshSystemInfo();
  }

  Future<void> stopTunnel() async {
    final res = await api.postJson('/api/tunnel/stop', {});
    tunnel = TunnelStatus.fromJson(res);
    fastSnapshot = null;
    await refreshSystemInfo();
  }

  Future<TunnelFastSnapshot> collectFastTunnelInfo() async {
    final snap = await TunnelInfoCollector.collect(
      mcpBaseUrl: api.normalizedBase,
      fallbackPublicUrl: tunnel.publicUrl,
    );
    fastSnapshot = snap;
    if (snap.publicUrl.isNotEmpty && tunnel.publicUrl.isEmpty) {
      tunnel = TunnelStatus(
        state: 'running',
        mode: tunnel.mode,
        publicUrl: snap.publicUrl,
        lastError: tunnel.lastError,
      );
    }
    notifyListeners();
    return snap;
  }

  Future<void> refreshHookEvents({String? packageName, String? kind}) async {
    hookEnv = await NativeBridge.probeHookEnv();
    hookEvents = await NativeBridge.getHookEvents(packageName: packageName, kind: kind, limit: 100);
    notifyListeners();
  }

  Future<void> clearHookEvents() async {
    await NativeBridge.clearHookEvents();
    hookEvents = [];
    notifyListeners();
  }

  Future<String> rotateBearerToken() async {
    final res = await api.postJson('/api/auth/rotate', {});
    final nextToken = (res['token'] ?? '').toString();
    if (nextToken.isNotEmpty) {
      api.token = nextToken;
      final prefs = await SharedPreferences.getInstance();
      await prefs.setString(_prefToken, nextToken);
      _connectWs();
      await refreshSystemInfo();
    }
    return nextToken;
  }

  @override
  void dispose() {
    disconnect();
    localServer.stop();
    super.dispose();
  }
}
