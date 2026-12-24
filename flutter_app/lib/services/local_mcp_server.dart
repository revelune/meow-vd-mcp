import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math';

import 'native_bridge.dart';
import 'tunnel_info_collector.dart';

/// Pure Dart embedded MCP + REST + WebSocket server running directly inside the APK.
/// Eliminates the need for any external Linux container or Python server.
class LocalMcpServer {
  HttpServer? _server;
  String token = '';
  int port = 8765;
  final List<WebSocket> _wsClients = [];
  final List<Map<String, dynamic>> _audit = [];
  final List<Map<String, dynamic>> _approvals = [];

  bool get isRunning => _server != null;
  String get baseUrl => 'http://127.0.0.1:$port';

  static String generateToken() {
    final rand = Random.secure();
    final bytes = List<int>.generate(24, (_) => rand.nextInt(256));
    return base64UrlEncode(bytes).replaceAll('=', '');
  }

  Future<void> start({required String bearerToken, int bindPort = 8765}) async {
    token = bearerToken.isNotEmpty ? bearerToken : generateToken();
    port = bindPort;
    if (_server != null) return;

    _server = await HttpServer.bind(InternetAddress.loopbackIPv4, port, shared: true);
    _addAudit('system', 'local_mcp_start', 'Embedded Dart MCP server listening on 127.0.0.1:$port');
    _server!.listen(_handleRequest, onError: (_) {});
  }

  Future<void> stop() async {
    for (final ws in List<WebSocket>.from(_wsClients)) {
      try {
        await ws.close();
      } catch (_) {}
    }
    _wsClients.clear();
    await _server?.close(force: true);
    _server = null;
  }

  void _addAudit(String category, String action, String detail, {String status = 'ok'}) {
    _audit.insert(0, {
      'ts': DateTime.now().millisecondsSinceEpoch / 1000.0,
      'category': category,
      'action': action,
      'detail': detail,
      'status': status,
    });
    if (_audit.length > 200) _audit.removeLast();
  }

  bool _isAuthorized(HttpRequest req) {
    final auth = req.headers.value(HttpHeaders.authorizationHeader) ?? '';
    if (auth == 'Bearer $token') return true;
    final qTok = req.uri.queryParameters['token'] ?? '';
    return qTok == token;
  }

  bool _isForwardedFromTunnel(HttpRequest req) {
    return req.headers.value('cf-connecting-ip') != null ||
        req.headers.value('x-forwarded-for') != null;
  }

  Future<void> _sendJson(HttpRequest req, int code, Map<String, dynamic> body) async {
    req.response.statusCode = code;
    req.response.headers.contentType = ContentType.json;
    req.response.write(jsonEncode(body));
    await req.response.close();
  }

  Future<Map<String, dynamic>> _readJsonBody(HttpRequest req) async {
    try {
      final text = await utf8.decoder.bind(req).join();
      if (text.trim().isEmpty) return {};
      final decoded = jsonDecode(text);
      return decoded is Map<String, dynamic> ? decoded : {};
    } catch (_) {
      return {};
    }
  }

  Future<void> _handleRequest(HttpRequest req) async {
    final path = req.uri.path;
    final method = req.method;

    // Public health check
    if (method == 'GET' && path == '/healthz') {
      await _sendJson(req, 200, {
        'ok': true,
        'mode': 'standalone_apk',
        'version': '2.0.0',
        'port': port,
      });
      return;
    }

    // Security guard: block internal-only endpoints if forwarded from public Cloudflare Tunnel
    if ((path.startsWith('/api/internal/') || path == '/api/hooks/ingest') && _isForwardedFromTunnel(req)) {
      await _sendJson(req, 403, {'error': 'Loopback-only endpoint blocked over tunnel'});
      return;
    }

    if (!_isAuthorized(req)) {
      await _sendJson(req, 401, {'error': 'Unauthorized: invalid Bearer token'});
      return;
    }

    if (path == '/ws/control' && WebSocketTransformer.isUpgradeRequest(req)) {
      final ws = await WebSocketTransformer.upgrade(req);
      _wsClients.add(ws);
      final tunnel = await NativeBridge.getCloudflaredStatus();
      ws.add(jsonEncode({
        'type': 'hello',
        'pending_count': _approvals.where((e) => e['status'] == 'pending').length,
        'tunnel': tunnel,
      }));
      ws.listen(
        (_) {},
        onDone: () => _wsClients.remove(ws),
        onError: (_) => _wsClients.remove(ws),
      );
      return;
    }

    // Streamable HTTP MCP Endpoint (permissive Accept handling for Claude/Cursor/OpenCode/Gemini CLI)
    if (method == 'POST' && path == '/mcp') {
      await _handleMcp(req);
      return;
    }

    if (method == 'GET' && path == '/api/system/info') {
      final env = await NativeBridge.getDeviceEnv();
      final tunnel = await NativeBridge.getCloudflaredStatus();
      await _sendJson(req, 200, {
        'mode': 'standalone_apk',
        'effective_base_url': baseUrl,
        'pending_approvals': _approvals.where((e) => e['status'] == 'pending').length,
        'display': {'driver': 'android-embedded-vd', 'device': env['model'] ?? 'Android'},
        'tunnel': tunnel,
        'privilege': env['privilege'] ?? {},
      });
      return;
    }

    if (method == 'GET' && path == '/api/display/diagnostics') {
      final env = await NativeBridge.getDeviceEnv();
      final priv = (env['privilege'] as Map?) ?? {};
      await _sendJson(req, 200, {
        'driver': 'standalone-apk (${priv['mode'] ?? 'none'})',
        'device': env['model'] ?? 'Android',
        'sdk_int': env['sdkInt'] ?? 0,
        'shizuku_alive': priv['shizukuAlive'] == true,
        'shizuku_granted': priv['shizukuGranted'] == true,
        'shizuku_uid': priv['shizukuUid'] ?? -1,
        'has_su': priv['hasSu'] == true,
        'adb_input_enabled': priv['adbInputEnabled'] == true,
        'has_cloudflared': priv['hasCloudflared'] == true,
      });
      return;
    }

    if (method == 'GET' && path == '/api/display/apps') {
      final query = (req.uri.queryParameters['query'] ?? '').toLowerCase();
      final res = await NativeBridge.execPrivileged('pm list packages -3');
      final apps = <Map<String, dynamic>>[];
      if (res['ok'] == true && res['output'] is String) {
        for (final line in (res['output'] as String).split('\n')) {
          final pkg = line.replaceFirst('package:', '').trim();
          if (pkg.isEmpty) continue;
          if (query.isNotEmpty && !pkg.toLowerCase().contains(query)) continue;
          apps.add({'package': pkg, 'label': pkg.split('.').last});
        }
      }
      await _sendJson(req, 200, {'apps': apps});
      return;
    }

    if (method == 'POST' && path == '/api/display/launch') {
      final body = await _readJsonBody(req);
      final pkg = (body['package_name'] ?? '').toString();
      if (pkg.isEmpty) {
        await _sendJson(req, 400, {'error': 'package_name required'});
        return;
      }
      final res = await NativeBridge.execPrivileged('monkey -p $pkg -c android.intent.category.LAUNCHER 1');
      _addAudit('display', 'launch_app', pkg, status: res['ok'] == true ? 'ok' : 'error');
      await _sendJson(req, 200, res);
      return;
    }

    if (method == 'POST' && path == '/api/display/mode') {
      await _sendJson(req, 200, {'ok': true});
      return;
    }

    if (method == 'GET' && path == '/api/approvals') {
      await _sendJson(req, 200, {
        'pending_count': _approvals.where((e) => e['status'] == 'pending').length,
        'items': _approvals,
        'session_grants': const [],
      });
      return;
    }

    if (method == 'GET' && path == '/api/audit') {
      await _sendJson(req, 200, {'entries': _audit});
      return;
    }

    if (method == 'POST' && path == '/api/shell/exec') {
      final body = await _readJsonBody(req);
      final cmd = (body['cmd'] ?? body['command'] ?? '').toString();
      final res = await NativeBridge.execPrivileged(cmd);
      _addAudit('shell', 'exec', cmd, status: res['ok'] == true ? 'ok' : 'error');
      await _sendJson(req, 200, res);
      return;
    }

    if (method == 'POST' && path == '/api/tunnel/start') {
      final body = await _readJsonBody(req);
      final res = await NativeBridge.startCloudflared(
        mode: (body['mode'] ?? 'quick').toString(),
        targetUrl: baseUrl,
        token: (body['token'] ?? '').toString(),
        hostname: (body['hostname'] ?? '').toString(),
      );
      _addAudit('tunnel', 'start', '${res['mode']} -> ${res['state']}');
      await _sendJson(req, 200, res);
      return;
    }

    if (method == 'POST' && path == '/api/tunnel/stop') {
      final res = await NativeBridge.stopCloudflared();
      _addAudit('tunnel', 'stop', 'stopped');
      await _sendJson(req, 200, res);
      return;
    }

    if (method == 'POST' && path == '/api/auth/rotate') {
      token = generateToken();
      _addAudit('auth', 'rotate_token', 'Bearer token rotated');
      await _sendJson(req, 200, {'token': token});
      return;
    }

    if (method == 'GET' && path == '/api/hooks/events') {
      final pkg = req.uri.queryParameters['package'];
      final kind = req.uri.queryParameters['kind'];
      final limit = int.tryParse(req.uri.queryParameters['limit'] ?? '80') ?? 80;
      final events = await NativeBridge.getHookEvents(packageName: pkg, kind: kind, limit: limit);
      await _sendJson(req, 200, {'events': events, 'count': events.length});
      return;
    }

    if (method == 'POST' && path == '/api/hooks/clear') {
      await NativeBridge.clearHookEvents();
      await _sendJson(req, 200, {'ok': true});
      return;
    }

    if (method == 'GET' && path == '/api/fs/list') {
      final dirPath = req.uri.queryParameters['path'] ?? '/sdcard';
      final dir = Directory(dirPath);
      final items = <Map<String, dynamic>>[];
      try {
        if (await dir.exists()) {
          await for (final entity in dir.list()) {
            final stat = await entity.stat();
            items.add({
              'name': entity.uri.pathSegments.where((s) => s.isNotEmpty).last,
              'path': entity.path,
              'is_dir': entity is Directory,
              'size': stat.size,
            });
          }
        }
      } catch (_) {}
      await _sendJson(req, 200, {'path': dirPath, 'items': items});
      return;
    }

    await _sendJson(req, 404, {'error': 'Not found: $path'});
  }

  Future<void> _handleMcp(HttpRequest req) async {
    final rpc = await _readJsonBody(req);
    final id = rpc['id'];
    final method = (rpc['method'] ?? '').toString();
    final params = (rpc['params'] is Map<String, dynamic>) ? rpc['params'] as Map<String, dynamic> : <String, dynamic>{};

    if (method == 'notifications/initialized') {
      req.response.statusCode = 202;
      await req.response.close();
      return;
    }

    if (method == 'initialize') {
      await _sendJson(req, 200, {
        'jsonrpc': '2.0',
        'id': id,
        'result': {
          'protocolVersion': '2025-03-26',
          'serverInfo': {'name': 'meow-vd-studio-standalone', 'version': '2.0.0'},
          'capabilities': {'tools': {}},
        },
      });
      return;
    }

    if (method == 'tools/list') {
      await _sendJson(req, 200, {
        'jsonrpc': '2.0',
        'id': id,
        'result': {
          'tools': [
            {
              'name': 'device_diagnostics',
              'description': 'Inspect Android device, Shizuku/Sui/Root privilege status, HyperOS adbinput, and cloudflared readiness.',
              'inputSchema': {'type': 'object', 'properties': {}},
            },
            {
              'name': 'shell_exec',
              'description': 'Execute a shell command via Shizuku/Sui UserService or Root su.',
              'inputSchema': {
                'type': 'object',
                'properties': {'cmd': {'type': 'string'}},
                'required': ['cmd'],
              },
            },
            {
              'name': 'hook_events_read',
              'description': 'Read recent LSPosed/Xposed QA hook events (Activity lifecycle, touch, WebView debug) captured by Meow VD Studio.',
              'inputSchema': {
                'type': 'object',
                'properties': {
                  'package': {'type': 'string'},
                  'kind': {'type': 'string'},
                  'limit': {'type': 'integer'},
                },
              },
            },
            {
              'name': 'tunnel_fast_info',
              'description': 'Fast (<1s) parallel snapshot of Cloudflare Tunnel URL, PoPs, HA connections, latency, and device auth mode.',
              'inputSchema': {'type': 'object', 'properties': {}},
            },
          ],
        },
      });
      return;
    }

    if (method == 'tools/call') {
      final name = (params['name'] ?? '').toString();
      final args = (params['arguments'] is Map<String, dynamic>)
          ? params['arguments'] as Map<String, dynamic>
          : <String, dynamic>{};

      dynamic toolOut;
      if (name == 'device_diagnostics') {
        toolOut = await NativeBridge.getDeviceEnv();
      } else if (name == 'shell_exec') {
        toolOut = await NativeBridge.execPrivileged((args['cmd'] ?? '').toString());
      } else if (name == 'hook_events_read') {
        final evs = await NativeBridge.getHookEvents(
          packageName: args['package']?.toString(),
          kind: args['kind']?.toString(),
          limit: (args['limit'] as num?)?.toInt() ?? 50,
        );
        toolOut = {'count': evs.length, 'events': evs};
      } else if (name == 'tunnel_fast_info') {
        final snap = await TunnelInfoCollector.collect(mcpBaseUrl: baseUrl);
        toolOut = snap.toJson(mcpUrl: '${snap.publicUrl.isNotEmpty ? snap.publicUrl : baseUrl}/mcp', token: token);
      } else {
        toolOut = {'error': 'Unknown tool: $name'};
      }

      _addAudit('mcp', name, jsonEncode(args));
      await _sendJson(req, 200, {
        'jsonrpc': '2.0',
        'id': id,
        'result': {
          'content': [
            {'type': 'text', 'text': const JsonEncoder.withIndent('  ').convert(toolOut)},
          ],
        },
      });
      return;
    }

    await _sendJson(req, 200, {
      'jsonrpc': '2.0',
      'id': id,
      'error': {'code': -32601, 'message': 'Method not found: $method'},
    });
  }
}
