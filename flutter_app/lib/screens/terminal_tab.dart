import 'package:flutter/material.dart';

import '../services/app_controller.dart';
import '../theme/app_theme.dart';

class TerminalTab extends StatefulWidget {
  final AppController controller;

  const TerminalTab({super.key, required this.controller});

  @override
  State<TerminalTab> createState() => _TerminalTabState();
}

class _TerminalTabState extends State<TerminalTab> {
  final _cmdCtrl = TextEditingController();
  final _cwdCtrl = TextEditingController();
  String _mode = 'normal';
  String _output = '准备就绪。输入命令并点击执行。';
  bool _running = false;

  @override
  void dispose() {
    _cmdCtrl.dispose();
    _cwdCtrl.dispose();
    super.dispose();
  }

  Future<void> _run() async {
    final cmd = _cmdCtrl.text.trim();
    if (cmd.isEmpty) return;
    setState(() {
      _running = true;
      _output = '\$ $cmd\n执行中...';
    });
    try {
      final res = await widget.controller.api.postJson('/api/shell/exec', {
        'command': cmd,
        'mode': _mode,
        if (_cwdCtrl.text.trim().isNotEmpty) 'cwd': _cwdCtrl.text.trim(),
      });
      if (!mounted) return;
      if (res['status'] == 'PENDING_APPROVAL') {
        setState(() {
          _output = '[需要人工审批] approval_id=${res['approval_id']}\n请切换到「审批」页放行。';
        });
      } else {
        final buf = StringBuffer()
          ..writeln('\$ $cmd  (exit=${res['exit_code']}, ${res['duration_ms']}ms)');
        final out = (res['stdout'] ?? '').toString();
        final err = (res['stderr'] ?? '').toString();
        if (out.isNotEmpty) buf.writeln(out);
        if (err.isNotEmpty) buf.writeln('[stderr]\n$err');
        setState(() => _output = buf.toString().trimRight());
      }
    } catch (e) {
      if (mounted) setState(() => _output = 'Error: $e');
    } finally {
      if (mounted) setState(() => _running = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final c = widget.controller;

    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        Card(
          child: Padding(
            padding: const EdgeInsets.all(14),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                const Text('Shell 命令控制台', style: TextStyle(fontWeight: FontWeight.w600)),
                const SizedBox(height: 10),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: [
                    SegmentedButton<String>(
                      segments: const [
                        ButtonSegment(value: 'normal', label: Text('normal')),
                        ButtonSegment(value: 'shizuku', label: Text('shizuku')),
                        ButtonSegment(value: 'root', label: Text('root')),
                      ],
                      selected: {_mode},
                      onSelectionChanged: (s) => setState(() => _mode = s.first),
                    ),
                    SizedBox(
                      width: 220,
                      child: TextField(
                        controller: _cwdCtrl,
                        style: const TextStyle(fontFamily: 'monospace', fontSize: 12),
                        decoration: const InputDecoration(hintText: '工作目录 (默认工作区)'),
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 10),
                Row(
                  children: [
                    Expanded(
                      child: TextField(
                        controller: _cmdCtrl,
                        onSubmitted: (_) => _run(),
                        style: const TextStyle(fontFamily: 'monospace', fontSize: 12.5),
                        decoration: const InputDecoration(hintText: '例如: uname -a && ls -la'),
                      ),
                    ),
                    const SizedBox(width: 8),
                    FilledButton(
                      onPressed: _running ? null : _run,
                      child: Text(_running ? '运行中' : '执行'),
                    ),
                  ],
                ),
                const SizedBox(height: 10),
                Container(
                  width: double.infinity,
                  constraints: const BoxConstraints(minHeight: 130, maxHeight: 260),
                  padding: const EdgeInsets.all(12),
                  decoration: BoxDecoration(
                    color: const Color(0xFF070A10),
                    borderRadius: BorderRadius.circular(8),
                    border: Border.all(color: const Color(0xFF252F42)),
                  ),
                  child: SingleChildScrollView(
                    child: SelectableText(
                      _output,
                      style: const TextStyle(
                        fontFamily: 'monospace',
                        fontSize: 12,
                        color: Color(0xFFDBEAFE),
                      ),
                    ),
                  ),
                ),
              ],
            ),
          ),
        ),
        const SizedBox(height: 14),
        Card(
          child: Padding(
            padding: const EdgeInsets.all(14),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  mainAxisAlignment: MainAxisAlignment.spaceBetween,
                  children: [
                    const Text('实时 MCP 与安全审计日志', style: TextStyle(fontWeight: FontWeight.w600)),
                    TextButton(onPressed: c.refreshAudit, child: const Text('刷新')),
                  ],
                ),
                const SizedBox(height: 6),
                if (c.auditEntries.isEmpty)
                  const Text('暂无审计日志')
                else
                  ...c.auditEntries.take(40).map((e) {
                    final ok = e.status == 'ok' || e.status == 'EXECUTED' || e.status == 'APPROVED';
                    final warn = e.status == 'PENDING_APPROVAL';
                    final color = ok
                        ? AppTheme.okColor
                        : warn
                            ? AppTheme.warnColor
                            : AppTheme.dangerColor;
                    return ListTile(
                      dense: true,
                      contentPadding: EdgeInsets.zero,
                      leading: Container(
                        padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
                        decoration: BoxDecoration(
                          color: color.withAlpha(35),
                          borderRadius: BorderRadius.circular(6),
                        ),
                        child: Text(
                          e.status,
                          style: TextStyle(fontSize: 10, color: color, fontWeight: FontWeight.bold),
                        ),
                      ),
                      title: Text(
                        e.summary,
                        style: const TextStyle(fontSize: 12.5),
                        overflow: TextOverflow.ellipsis,
                      ),
                      subtitle: Text(
                        '${e.toolName.isNotEmpty ? e.toolName : e.eventType} · ${e.latencyMs}ms',
                        style: const TextStyle(fontFamily: 'monospace', fontSize: 11),
                      ),
                    );
                  }),
              ],
            ),
          ),
        ),
      ],
    );
  }
}
