import 'package:flutter/material.dart';

import '../services/app_controller.dart';
import '../services/native_bridge.dart';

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
  bool _obscure = true;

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

  Future<void> _submit() async {
    setState(() => _loading = true);
    await widget.controller.connect(_urlCtrl.text, _tokenCtrl.text);
    if (mounted) setState(() => _loading = false);
  }

  @override
  Widget build(BuildContext context) {
    final env = widget.controller.androidEnv;
    final isAndroid = env['platform'] == 'android';

    return Scaffold(
      body: Center(
        child: SingleChildScrollView(
          padding: const EdgeInsets.all(20),
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 420),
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
                          width: 14,
                          height: 14,
                          decoration: BoxDecoration(
                            borderRadius: BorderRadius.circular(4),
                            gradient: const LinearGradient(
                              colors: [Color(0xFF4F8CFF), Color(0xFF22C55E)],
                            ),
                          ),
                        ),
                        const SizedBox(width: 10),
                        const Text(
                          'Meow VD Studio',
                          style: TextStyle(fontSize: 18, fontWeight: FontWeight.bold),
                        ),
                      ],
                    ),
                    const SizedBox(height: 8),
                    Text(
                      '连接到本地 Termux/Droidspaces 或 Cloudflare Tunnel 公网 MCP 服务。',
                      style: Theme.of(context).textTheme.bodySmall,
                    ),
                    const SizedBox(height: 18),
                    TextField(
                      controller: _urlCtrl,
                      decoration: const InputDecoration(
                        labelText: '服务端地址',
                        hintText: 'http://127.0.0.1:8765 或 https://xxx.trycloudflare.com',
                      ),
                    ),
                    const SizedBox(height: 12),
                    TextField(
                      controller: _tokenCtrl,
                      obscureText: _obscure,
                      decoration: InputDecoration(
                        labelText: 'Bearer Token',
                        hintText: '粘贴启动终端打印的访问令牌',
                        suffixIcon: IconButton(
                          icon: Icon(_obscure ? Icons.visibility_off : Icons.visibility),
                          onPressed: () => setState(() => _obscure = !_obscure),
                        ),
                      ),
                    ),
                    if (widget.controller.lastError != null) ...[
                      const SizedBox(height: 10),
                      Text(
                        widget.controller.lastError!,
                        style: const TextStyle(color: Color(0xFFEF4444), fontSize: 12.5),
                      ),
                    ],
                    const SizedBox(height: 16),
                    FilledButton(
                      onPressed: _loading ? null : _submit,
                      child: _loading
                          ? const SizedBox(
                              height: 18,
                              width: 18,
                              child: CircularProgressIndicator(strokeWidth: 2),
                            )
                          : const Text('连接并进入 Studio'),
                    ),
                    if (isAndroid) ...[
                      const Divider(height: 28),
                      Text(
                        '本机 Android 环境: ${env['model']} (API ${env['sdkInt']})',
                        style: Theme.of(context).textTheme.bodySmall,
                      ),
                      const SizedBox(height: 6),
                      Wrap(
                        spacing: 8,
                        runSpacing: 6,
                        children: [
                          Chip(
                            label: Text('vd-daemon.dex: ${env['hasDaemonDex'] == true ? "就绪" : "未推送"}'),
                            visualDensity: VisualDensity.compact,
                          ),
                          Chip(
                            label: Text('Root/su: ${env['hasSu'] == true ? "可用" : "无"}'),
                            visualDensity: VisualDensity.compact,
                          ),
                        ],
                      ),
                      if (env['hasDaemonDex'] == true && env['hasSu'] == true) ...[
                        const SizedBox(height: 8),
                        OutlinedButton.icon(
                          icon: const Icon(Icons.play_arrow, size: 18),
                          label: const Text('一键通过 Root 降权拉起 vd-daemon (UID 2000)'),
                          onPressed: () async {
                            final ok = await NativeBridge.startDaemonViaRoot();
                            if (!context.mounted) return;
                            ScaffoldMessenger.of(context).showSnackBar(
                              SnackBar(content: Text(ok ? '已提交守护进程启动命令' : '启动失败，请检查 Root 授权')),
                            );
                          },
                        ),
                      ],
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
