import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../services/app_controller.dart';
import '../theme/app_theme.dart';

class HooksTab extends StatefulWidget {
  final AppController controller;

  const HooksTab({super.key, required this.controller});

  @override
  State<HooksTab> createState() => _HooksTabState();
}

class _HooksTabState extends State<HooksTab> {
  String _kindFilter = 'all';

  @override
  void initState() {
    super.initState();
    widget.controller.refreshHookEvents();
  }

  @override
  Widget build(BuildContext context) {
    final c = widget.controller;
    final env = c.hookEnv;
    final filtered = c.hookEvents.where((e) {
      if (_kindFilter == 'all') return true;
      return e['kind'] == _kindFilter;
    }).toList();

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
                    const Text('Hook 测试与运行环境', style: TextStyle(fontWeight: FontWeight.w600, fontSize: 15)),
                    const Spacer(),
                    IconButton(
                      tooltip: '刷新事件',
                      icon: const Icon(Icons.refresh),
                      onPressed: () => c.refreshHookEvents(),
                    ),
                    IconButton(
                      tooltip: '清空日志',
                      icon: const Icon(Icons.delete_outline),
                      onPressed: c.clearHookEvents,
                    ),
                  ],
                ),
                const SizedBox(height: 8),
                Wrap(
                  spacing: 8,
                  runSpacing: 6,
                  children: [
                    Chip(
                      label: Text('LSPosed 入口: ${env['xposedEntryReady'] == true ? "已内置" : "未知"}'),
                      backgroundColor: AppTheme.okColor.withAlpha(35),
                      visualDensity: VisualDensity.compact,
                    ),
                    Chip(
                      label: Text('KernelSU: ${env['hasKernelSU'] == true ? "已检测" : "未检测"}'),
                      visualDensity: VisualDensity.compact,
                    ),
                    Chip(
                      label: Text('KSU 增强模块: ${env['hasKsuModule'] == true ? "已刷入" : "未安装"}'),
                      visualDensity: VisualDensity.compact,
                    ),
                    Chip(
                      label: Text('Frida Server: ${env['hasFridaServer'] == true ? "就绪" : "未推送"}'),
                      visualDensity: VisualDensity.compact,
                    ),
                  ],
                ),
                const SizedBox(height: 10),
                Text(
                  '在 LSPosed Manager 中启用「Meow VD Studio」并勾选目标测试 App 后，Activity 生命周期、触摸坐标、WebView 调试事件会通过本地广播安全回传至此，并可通过 MCP 工具 hook_events_read 读取。',
                  style: Theme.of(context).textTheme.bodySmall,
                ),
              ],
            ),
          ),
        ),
        const SizedBox(height: 12),
        Wrap(
          spacing: 6,
          children: [
            for (final item in const [
              ('all', '全部'),
              ('lifecycle', 'Activity 生命周期'),
              ('touch', '触摸事件'),
              ('webview', 'WebView 调试'),
            ])
              ChoiceChip(
                label: Text(item.$2),
                selected: _kindFilter == item.$1,
                onSelected: (_) => setState(() => _kindFilter = item.$1),
              ),
            const SizedBox(width: 8),
            TextButton.icon(
              icon: const Icon(Icons.copy, size: 16),
              label: const Text('复制 JSON'),
              onPressed: () async {
                final text = const JsonEncoder.withIndent('  ').convert(filtered);
                await Clipboard.setData(ClipboardData(text: text));
                if (!context.mounted) return;
                ScaffoldMessenger.of(context).showSnackBar(
                  SnackBar(content: Text('已复制 ${filtered.length} 条 Hook 事件')),
                );
              },
            ),
          ],
        ),
        const SizedBox(height: 10),
        if (filtered.isEmpty)
          const Card(
            child: Padding(
              padding: EdgeInsets.all(24),
              child: Center(
                child: Text('暂无 Hook 事件。在 LSPosed 中勾选目标 App 并重启目标应用后即可实时捕获。'),
              ),
            ),
          )
        else
          for (final ev in filtered)
            Card(
              margin: const EdgeInsets.only(bottom: 8),
              child: ListTile(
                dense: true,
                leading: Chip(
                  label: Text((ev['kind'] ?? 'hook').toString(), style: const TextStyle(fontSize: 11)),
                  visualDensity: VisualDensity.compact,
                ),
                title: Text(
                  '${ev['package'] ?? ''} · ${ev['summary'] ?? ''}',
                  style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w500),
                ),
                subtitle: Text(
                  (ev['data'] ?? '').toString(),
                  maxLines: 2,
                  overflow: TextOverflow.ellipsis,
                  style: const TextStyle(fontFamily: 'monospace', fontSize: 11),
                ),
              ),
            ),
      ],
    );
  }
}
