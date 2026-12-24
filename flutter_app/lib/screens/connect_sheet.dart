import 'package:flutter/material.dart';

import '../services/app_controller.dart';
import '../services/native_bridge.dart';
import '../theme/app_theme.dart';

class ConnectView extends StatefulWidget {
  final AppController controller;

  const ConnectView({super.key, required this.controller});

  @override
  State<ConnectView> createState() => _ConnectViewState();
}

class _ConnectViewState extends State<ConnectView> {
  late final TextEditingController _urlCtrl;
  late final TextEditingController _tokenCtrl;
  bool _loading = false;
  bool _standaloneLoading = false;
  bool _obscure = true;
  bool _showRemote = false;

  @override
  void initState() {
    super.initState();
    _urlCtrl = TextEditingController(text: widget.controller.api.baseUrl);
    _tokenCtrl = TextEditingController(text: widget.controller.api.token);
  }

  @override
  void dispose() {
    _urlCtrl.dispose();
    _tokenCtrl.dispose();
    super.dispose();
  }

  Future<void> _startStandalone() async {
    setState(() => _standaloneLoading = true);
    await widget.controller.startStandaloneMode();
    if (mounted) setState(() => _standaloneLoading = false);
  }

  Future<void> _submitRemote() async {
    setState(() => _loading = true);
    await widget.controller.connect(_urlCtrl.text, _tokenCtrl.text);
    if (mounted) setState(() => _loading = false);
  }

  @override
  Widget build(BuildContext context) {
    final c = widget.controller;
    final env = c.androidEnv;
    final isAndroid = env['platform'] == 'android';
    final priv = (env['privilege'] as Map?) ?? {};
    final privMode = (priv['mode'] ?? 'none').toString();
    final shizukuAlive = priv['shizukuAlive'] == true;
    final shizukuGranted = priv['shizukuGranted'] == true;
    final hasSu = priv['hasSu'] == true || env['hasSu'] == true;

    return Scaffold(
      body: Center(
        child: SingleChildScrollView(
          padding: const EdgeInsets.all(20),
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 440),
            child: Card(
              child: Padding(
                padding: const EdgeInsets.all(24),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Row(
                      children: [
                        Container(
                          width: 16,
                          height: 16,
                          decoration: BoxDecoration(
                            borderRadius: BorderRadius.circular(5),
                            gradient: const LinearGradient(
                              colors: [Color(0xFF2558E8), Color(0xFF00B8D4)],
                            ),
                          ),
                        ),
                        const SizedBox(width: 10),
                        const Text(
                          'Meow VD Studio 2.0',
                          style: TextStyle(fontSize: 18, fontWeight: FontWeight.bold),
                        ),
                      ],
                    ),
                    const SizedBox(height: 6),
                    Text(
                      '单 APK 独立运行（免容器）：内嵌 MCP 服务、Shizuku/Sui + Root 双模授权、极速公网穿透与 LSPosed Hook 测试。',
                      style: Theme.of(context).textTheme.bodySmall,
                    ),
                    const SizedBox(height: 16),
                    FilledButton.icon(
                      icon: _standaloneLoading
                          ? const SizedBox(
                              height: 16,
                              width: 16,
                              child: CircularProgressIndicator(strokeWidth: 2),
                            )
                          : const Icon(Icons.rocket_launch_outlined),
                      label: const Text('一键启动本机独立模式 (免容器)'),
                      onPressed: _standaloneLoading ? null : _startStandalone,
                    ),
                    if (isAndroid) ...[
                      const SizedBox(height: 14),
                      Container(
                        padding: const EdgeInsets.all(12),
                        decoration: BoxDecoration(
                          color: Colors.blueGrey.withAlpha(24),
                          borderRadius: BorderRadius.circular(10),
                        ),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              '${env['model']} · Android API ${env['sdkInt']} · 授权: $privMode',
                              style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600),
                            ),
                            const SizedBox(height: 8),
                            Wrap(
                              spacing: 6,
                              runSpacing: 6,
                              children: [
                                Chip(
                                  label: Text(
                                    shizukuGranted
                                        ? 'Shizuku/Sui: 已授权 (UID ${priv['shizukuUid']})'
                                        : (shizukuAlive ? 'Shizuku/Sui: 待授权' : 'Shizuku/Sui: 未运行'),
                                    style: const TextStyle(fontSize: 11.5),
                                  ),
                                  backgroundColor: (shizukuGranted ? AppTheme.okColor : Colors.grey).withAlpha(35),
                                  visualDensity: VisualDensity.compact,
                                ),
                                Chip(
                                  label: Text(
                                    hasSu ? 'Root/KSU: 可用' : 'Root/KSU: 无',
                                    style: const TextStyle(fontSize: 11.5),
                                  ),
                                  backgroundColor: (hasSu ? AppTheme.okColor : Colors.grey).withAlpha(35),
                                  visualDensity: VisualDensity.compact,
                                ),
                              ],
                            ),
                            const SizedBox(height: 8),
                            Wrap(
                              spacing: 8,
                              runSpacing: 6,
                              children: [
                                if (shizukuAlive && !shizukuGranted)
                                  OutlinedButton.icon(
                                    icon: const Icon(Icons.verified_user_outlined, size: 16),
                                    label: const Text('请求 Shizuku / Sui 授权'),
                                    onPressed: () async {
                                      await c.requestShizukuPermission();
                                    },
                                  ),
                                OutlinedButton.icon(
                                  icon: const Icon(Icons.play_arrow, size: 16),
                                  label: const Text('拉起 vd-daemon (UID 2000)'),
                                  onPressed: () async {
                                    final res = await NativeBridge.startDaemon();
                                    if (!context.mounted) return;
                                    ScaffoldMessenger.of(context).showSnackBar(
                                      SnackBar(
                                        content: Text(res['ok'] == true
                                            ? '守护进程已启动 (${res['mode']})'
                                            : '启动失败: ${res['error'] ?? '请检查 Shizuku/Root 授权'}'),
                                      ),
                                    );
                                  },
                                ),
                              ],
                            ),
                          ],
                        ),
                      ),
                    ],
                    if (c.lastError != null) ...[
                      const SizedBox(height: 10),
                      Text(
                        c.lastError!,
                        style: const TextStyle(color: Color(0xFFEF4444), fontSize: 12.5),
                      ),
                    ],
                    const SizedBox(height: 12),
                    TextButton(
                      onPressed: () => setState(() => _showRemote = !_showRemote),
                      child: Text(_showRemote ? '收起远程服务端连接' : '高级：连接到远程容器 / 公网 MCP 服务'),
                    ),
                    if (_showRemote) ...[
                      const SizedBox(height: 8),
                      TextField(
                        controller: _urlCtrl,
                        decoration: const InputDecoration(
                          labelText: '服务端地址',
                          hintText: 'http://127.0.0.1:8765 或 https://xxx.trycloudflare.com',
                        ),
                      ),
                      const SizedBox(height: 10),
                      TextField(
                        controller: _tokenCtrl,
                        obscureText: _obscure,
                        decoration: InputDecoration(
                          labelText: 'Bearer Token',
                          suffixIcon: IconButton(
                            icon: Icon(_obscure ? Icons.visibility_off : Icons.visibility),
                            onPressed: () => setState(() => _obscure = !_obscure),
                          ),
                        ),
                      ),
                      const SizedBox(height: 12),
                      OutlinedButton(
                        onPressed: _loading ? null : _submitRemote,
                        child: _loading
                            ? const SizedBox(
                                height: 16,
                                width: 16,
                                child: CircularProgressIndicator(strokeWidth: 2),
                              )
                            : const Text('连接远程服务端'),
                      ),
                    ],
                  ],
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}
