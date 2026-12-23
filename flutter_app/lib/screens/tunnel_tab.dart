import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../services/app_controller.dart';
import '../theme/app_theme.dart';
import '../widgets/qr_badge.dart';

class TunnelTab extends StatefulWidget {
  final AppController controller;

  const TunnelTab({super.key, required this.controller});

  @override
  State<TunnelTab> createState() => _TunnelTabState();
}

class _TunnelTabState extends State<TunnelTab> {
  String _tunnelMode = 'quick';
  String _clientTab = 'claude';
  bool _revealToken = false;
  final _cfTokenCtrl = TextEditingController();
  final _cfHostCtrl = TextEditingController();

  @override
  void dispose() {
    _cfTokenCtrl.dispose();
    _cfHostCtrl.dispose();
    super.dispose();
  }

  Future<void> _copy(String text, String label) async {
    await Clipboard.setData(ClipboardData(text: text));
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text('已复制 $label')));
  }

  String _buildClientConfig() {
    final c = widget.controller;
    final base = c.tunnel.publicUrl.isNotEmpty
        ? c.tunnel.publicUrl
        : (c.sysInfo['effective_base_url']?.toString() ?? c.api.normalizedBase);
    final url = '$base/mcp';
    final tok = _revealToken ? c.api.token : '<YOUR_BEARER_TOKEN>';

    switch (_clientTab) {
      case 'claude':
        return 'claude mcp add --transport http meow-vd "$url" \\\n  --header "Authorization: Bearer $tok"';
      case 'cursor':
        return const JsonEncoder.withIndent('  ').convert({
          'mcpServers': {
            'meow-vd': {
              'url': url,
              'headers': {'Authorization': 'Bearer $tok'},
            }
          }
        });
      case 'vscode':
        return const JsonEncoder.withIndent('  ').convert({
          'servers': {
            'meow-vd': {
              'type': 'http',
              'url': url,
              'headers': {'Authorization': 'Bearer $tok'},
            }
          }
        });
      case 'opencode':
        return const JsonEncoder.withIndent('  ').convert({
          'mcp': {
            'meow-vd': {
              'type': 'remote',
              'url': url,
              'headers': {'Authorization': 'Bearer $tok'},
            }
          }
        });
      case 'cherry':
        return const JsonEncoder.withIndent('  ').convert({
          'name': 'Meow VD MCP',
          'type': 'streamableHttp',
          'baseUrl': url,
          'headers': {'Authorization': 'Bearer $tok'},
        });
      default:
        return 'curl -sS -X POST "$url" \\\n  -H "Authorization: Bearer $tok" \\\n  -H "Content-Type: application/json" \\\n  -d \'{"jsonrpc":"2.0","id":1,"method":"tools/list"}\'';
    }
  }

  @override
  Widget build(BuildContext context) {
    final c = widget.controller;
    final t = c.tunnel;
    final qrTarget = t.publicUrl.isNotEmpty ? t.publicUrl : c.api.normalizedBase;
    final cfgText = _buildClientConfig();

    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        Card(
          child: Padding(
            padding: const EdgeInsets.all(16),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    const Text('Cloudflare Tunnel 公网穿透', style: TextStyle(fontWeight: FontWeight.w600, fontSize: 15)),
                    const Spacer(),
                    Chip(
                      label: Text(t.state),
                      backgroundColor: (t.isRunning ? AppTheme.okColor : Colors.grey).withAlpha(40),
                      visualDensity: VisualDensity.compact,
                    ),
                  ],
                ),
                const SizedBox(height: 10),
                SegmentedButton<String>(
                  segments: const [
                    ButtonSegment(value: 'quick', label: Text('Quick Tunnel')),
                    ButtonSegment(value: 'named', label: Text('Named Tunnel')),
                  ],
                  selected: {_tunnelMode},
                  onSelectionChanged: (s) => setState(() => _tunnelMode = s.first),
                ),
                if (_tunnelMode == 'named') ...[
                  const SizedBox(height: 10),
                  TextField(
                    controller: _cfTokenCtrl,
                    obscureText: true,
                    decoration: const InputDecoration(labelText: 'Cloudflare Tunnel Token'),
                  ),
                  const SizedBox(height: 8),
                  TextField(
                    controller: _cfHostCtrl,
                    decoration: const InputDecoration(labelText: '公网域名 (例如 mcp.example.com)'),
                  ),
                ],
                const SizedBox(height: 12),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: [
                    FilledButton.icon(
                      icon: const Icon(Icons.play_arrow, size: 18),
                      label: const Text('启动公网穿透'),
                      onPressed: () async {
                        await c.startTunnel(
                          mode: _tunnelMode,
                          token: _cfTokenCtrl.text.trim(),
                          hostname: _cfHostCtrl.text.trim(),
                        );
                      },
                    ),
                    OutlinedButton.icon(
                      icon: const Icon(Icons.stop, size: 18),
                      label: const Text('停止隧道'),
                      style: OutlinedButton.styleFrom(foregroundColor: AppTheme.dangerColor),
                      onPressed: c.stopTunnel,
                    ),
                  ],
                ),
                if (t.publicUrl.isNotEmpty) ...[
                  const SizedBox(height: 12),
                  Container(
                    padding: const EdgeInsets.all(10),
                    decoration: BoxDecoration(
                      color: AppTheme.okColor.withAlpha(30),
                      borderRadius: BorderRadius.circular(10),
                      border: Border.all(color: AppTheme.okColor.withAlpha(90)),
                    ),
                    child: Row(
                      children: [
                        Expanded(
                          child: SelectableText(
                            '${t.publicUrl}/mcp',
                            style: const TextStyle(fontFamily: 'monospace', fontSize: 12.5),
                          ),
                        ),
                        IconButton(
                          icon: const Icon(Icons.copy, size: 18),
                          onPressed: () => _copy('${t.publicUrl}/mcp', '公网 MCP 地址'),
                        ),
                      ],
                    ),
                  ),
                ],
                const SizedBox(height: 14),
                Row(
                  children: [
                    QrBadge(data: qrTarget),
                    const SizedBox(width: 14),
                    Expanded(
                      child: Text(
                        t.lastError != null && t.lastError!.isNotEmpty
                            ? '状态提示: ${t.lastError}'
                            : '强制 HTTP/2 + IPv4 + 绕过本地代理（NO_PROXY=127.0.0.1），适配 Termux / Droidspaces / Clash。',
                        style: Theme.of(context).textTheme.bodySmall,
                      ),
                    ),
                  ],
                ),
              ],
            ),
          ),
        ),
        const SizedBox(height: 14),
        Card(
          child: Padding(
            padding: const EdgeInsets.all(16),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  alignment: WrapAlignment.spaceBetween,
                  crossAxisAlignment: WrapCrossAlignment.center,
                  children: [
                    const Text('访问凭证 & MCP 客户端配置', style: TextStyle(fontWeight: FontWeight.w600, fontSize: 15)),
                    Wrap(
                      spacing: 6,
                      children: [
                        TextButton(
                          onPressed: () => setState(() => _revealToken = !_revealToken),
                          child: Text(_revealToken ? '隐藏 Token' : '显示 Token'),
                        ),
                        TextButton(
                          onPressed: () => _copy(c.api.token, 'Bearer Token'),
                          child: const Text('复制 Token'),
                        ),
                        TextButton(
                          onPressed: () async {
                            await c.rotateBearerToken();
                            if (!context.mounted) return;
                            ScaffoldMessenger.of(context).showSnackBar(
                              const SnackBar(content: Text('Bearer Token 已轮换，旧客户端已失效')),
                            );
                          },
                          child: const Text('轮换', style: TextStyle(color: AppTheme.dangerColor)),
                        ),
                      ],
                    ),
                  ],
                ),
                const SizedBox(height: 8),
                Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: [
                    for (final item in const [
                      ('claude', 'Claude Code'),
                      ('cursor', 'Cursor'),
                      ('vscode', 'VS Code'),
                      ('opencode', 'OpenCode'),
                      ('cherry', 'Cherry Studio'),
                      ('curl', 'cURL'),
                    ])
                      ChoiceChip(
                        label: Text(item.$2),
                        selected: _clientTab == item.$1,
                        onSelected: (_) => setState(() => _clientTab = item.$1),
                      ),
                  ],
                ),
                const SizedBox(height: 10),
                Container(
                  width: double.infinity,
                  padding: const EdgeInsets.all(12),
                  decoration: BoxDecoration(
                    color: const Color(0xFF090C12),
                    borderRadius: BorderRadius.circular(10),
                    border: Border.all(color: const Color(0xFF252F42)),
                  ),
                  child: SelectableText(
                    cfgText,
                    style: const TextStyle(fontFamily: 'monospace', fontSize: 11.5),
                  ),
                ),
                const SizedBox(height: 8),
                Align(
                  alignment: Alignment.centerRight,
                  child: FilledButton.icon(
                    icon: const Icon(Icons.copy, size: 16),
                    label: const Text('一键复制配置'),
                    onPressed: () => _copy(cfgText, 'MCP 配置'),
                  ),
                ),
              ],
            ),
          ),
        ),
      ],
    );
  }
}
