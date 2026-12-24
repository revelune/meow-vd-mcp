import 'dart:convert';
import 'package:http/http.dart' as http;

import 'native_bridge.dart';

class TunnelFastSnapshot {
  final int collectedMs;
  final String publicUrl;
  final bool ready;
  final int haConnections;
  final List<String> edgePops;
  final int totalRequests;
  final String cloudflaredVersion;
  final int? loopbackMs;
  final String privilegeMode;
  final String deviceModel;
  final int sdkInt;

  const TunnelFastSnapshot({
    required this.collectedMs,
    required this.publicUrl,
    required this.ready,
    required this.haConnections,
    required this.edgePops,
    required this.totalRequests,
    required this.cloudflaredVersion,
    required this.loopbackMs,
    required this.privilegeMode,
    required this.deviceModel,
    required this.sdkInt,
  });

  Map<String, dynamic> toJson({required String mcpUrl, required String token, bool revealToken = false}) => {
        'collected_ms': collectedMs,
        'mcp_url': mcpUrl,
        'public_url': publicUrl,
        'bearer_token': revealToken ? token : '<REDACTED>',
        'ready': ready,
        'ha_connections': haConnections,
        'edge_pops': edgePops,
        'total_requests': totalRequests,
        'cloudflared_version': cloudflaredVersion,
        'loopback_ms': loopbackMs,
        'privilege_mode': privilegeMode,
        'device': deviceModel,
        'sdk_int': sdkInt,
      };

  String toMarkdown({required String mcpUrl, required String token, bool revealToken = false}) {
    final tok = revealToken ? token : '<REDACTED>';
    return [
      '### Meow VD Studio 极速环境快照 (${collectedMs}ms)',
      '- **MCP Endpoint**: `$mcpUrl`',
      '- **Bearer Token**: `$tok`',
      '- **Tunnel Ready**: ${ready ? "Ready" : "Not Ready"} (HA: $haConnections, PoPs: ${edgePops.isEmpty ? "-" : edgePops.join(", ")})',
      '- **Loopback Latency**: ${loopbackMs != null ? "${loopbackMs}ms" : "N/A"} | **Requests**: $totalRequests',
      '- **Cloudflared**: ${cloudflaredVersion.isEmpty ? "embedded" : cloudflaredVersion}',
      '- **Device / Auth**: $deviceModel (API $sdkInt) / `$privilegeMode`',
    ].join('\n');
  }
}

class TunnelInfoCollector {
  static Future<TunnelFastSnapshot> collect({
    int metricsPort = 49312,
    String mcpBaseUrl = 'http://127.0.0.1:8765',
    String fallbackPublicUrl = '',
  }) async {
    final totalSw = Stopwatch()..start();
    final client = http.Client();
    const timeout = Duration(milliseconds: 800);

    Future<String?> fetchText(String url) async {
      try {
        final r = await client.get(Uri.parse(url)).timeout(timeout);
        return r.statusCode >= 200 && r.statusCode < 300 ? r.body : null;
      } catch (_) {
        return null;
      }
    }

    Future<int?> measureHealth() async {
      final sw = Stopwatch()..start();
      try {
        final r = await client.get(Uri.parse('$mcpBaseUrl/healthz')).timeout(timeout);
        sw.stop();
        return r.statusCode == 200 ? sw.elapsedMilliseconds : null;
      } catch (_) {
        return null;
      }
    }

    try {
      final results = await Future.wait<dynamic>([
        fetchText('http://127.0.0.1:$metricsPort/quicktunnel'),
        fetchText('http://127.0.0.1:$metricsPort/ready'),
        fetchText('http://127.0.0.1:$metricsPort/metrics'),
        measureHealth(),
        NativeBridge.getDeviceEnv(),
      ]);

      final qtBody = results[0] as String?;
      final readyBody = results[1] as String?;
      final metricsBody = results[2] as String?;
      final loopbackMs = results[3] as int?;
      final env = (results[4] as Map<String, dynamic>?) ?? {};
      final priv = (env['privilege'] as Map?) ?? {};

      var pubUrl = fallbackPublicUrl;
      if (qtBody != null && qtBody.isNotEmpty) {
        try {
          final parsed = jsonDecode(qtBody);
          if (parsed is Map && parsed['hostname'] is String && (parsed['hostname'] as String).isNotEmpty) {
            pubUrl = 'https://${parsed['hostname']}';
          }
        } catch (_) {}
      }

      var ready = false;
      var haConns = 0;
      if (readyBody != null && readyBody.isNotEmpty) {
        try {
          final parsed = jsonDecode(readyBody);
          if (parsed is Map) {
            ready = parsed['status'] == 200 || (parsed['readyConnections'] is num && (parsed['readyConnections'] as num) > 0);
            haConns = (parsed['readyConnections'] as num?)?.toInt() ?? 0;
          }
        } catch (_) {}
      }

      final pops = <String>[];
      var totalReq = 0;
      var cfVer = '';
      if (metricsBody != null) {
        for (final line in metricsBody.split('\n')) {
          if (line.startsWith('#') || line.trim().isEmpty) continue;
          if (line.startsWith('cloudflared_tunnel_ha_connections ')) {
            haConns = double.tryParse(line.split(' ').last)?.toInt() ?? haConns;
          } else if (line.startsWith('cloudflared_tunnel_total_requests ')) {
            totalReq = double.tryParse(line.split(' ').last)?.toInt() ?? totalReq;
          } else if (line.startsWith('cloudflared_tunnel_server_locations{') && line.trim().endsWith(' 1')) {
            final m = RegExp(r'edge_location="([^"]+)"').firstMatch(line);
            if (m != null && !pops.contains(m.group(1)!)) {
              pops.add(m.group(1)!);
            }
          } else if (line.startsWith('build_info{')) {
            final m = RegExp(r'version="([^"]+)"').firstMatch(line);
            if (m != null) cfVer = m.group(1)!;
          }
        }
      }

      totalSw.stop();
      return TunnelFastSnapshot(
        collectedMs: totalSw.elapsedMilliseconds,
        publicUrl: pubUrl,
        ready: ready || haConns > 0,
        haConnections: haConns,
        edgePops: pops,
        totalRequests: totalReq,
        cloudflaredVersion: cfVer,
        loopbackMs: loopbackMs,
        privilegeMode: (priv['mode'] ?? 'none').toString(),
        deviceModel: (env['model'] ?? 'Local Device').toString(),
        sdkInt: (env['sdkInt'] as num?)?.toInt() ?? 0,
      );
    } finally {
      client.close();
    }
  }
}
