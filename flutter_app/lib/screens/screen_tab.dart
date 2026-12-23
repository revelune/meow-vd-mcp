import 'dart:convert';
import 'dart:math' as math;

import 'package:flutter/material.dart';

import '../services/app_controller.dart';

class ScreenTab extends StatefulWidget {
  final AppController controller;

  const ScreenTab({super.key, required this.controller});

  @override
  State<ScreenTab> createState() => _ScreenTabState();
}

class _ScreenTabState extends State<ScreenTab> {
  final _textCtrl = TextEditingController();
  final _appSearchCtrl = TextEditingController();
  bool _submitAfterText = true;
  Offset? _downNorm;
  DateTime? _downTime;
  Offset? _rippleLocal;

  @override
  void dispose() {
    _textCtrl.dispose();
    _appSearchCtrl.dispose();
    super.dispose();
  }

  void _sendText() {
    final txt = _textCtrl.text;
    if (txt.isEmpty) return;
    widget.controller.sendWs({'type': 'text', 'text': txt, 'submit': _submitAfterText});
    _textCtrl.clear();
    ScaffoldMessenger.of(context).showSnackBar(
      const SnackBar(content: Text('已发送文本到虚拟屏'), duration: Duration(seconds: 1)),
    );
  }

  void _showRipple(Offset pos) {
    setState(() => _rippleLocal = pos);
    Future.delayed(const Duration(milliseconds: 380), () {
      if (mounted && _rippleLocal == pos) {
        setState(() => _rippleLocal = null);
      }
    });
  }

  @override
  Widget build(BuildContext context) {
    final c = widget.controller;
    final wide = MediaQuery.of(context).size.width >= 960;

    final stage = Card(
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          children: [
            Wrap(
              spacing: 8,
              runSpacing: 8,
              alignment: WrapAlignment.spaceBetween,
              crossAxisAlignment: WrapCrossAlignment.center,
              children: [
                FilledButton.tonalIcon(
                  onPressed: () => c.setStreaming(!c.streaming),
                  icon: Icon(c.streaming ? Icons.pause : Icons.play_arrow, size: 18),
                  label: Text(c.streaming ? '暂停画面' : '恢复画面'),
                ),
                OutlinedButton.icon(
                  onPressed: () => c.setInputUnlocked(!c.inputUnlocked),
                  icon: Icon(c.inputUnlocked ? Icons.touch_app : Icons.lock_outline, size: 18),
                  label: Text(c.inputUnlocked ? '交互: 开启' : '交互: 锁定'),
                ),
                OutlinedButton.icon(
                  onPressed: c.captureSnapshot,
                  icon: const Icon(Icons.camera_alt_outlined, size: 18),
                  label: const Text('抓拍'),
                ),
              ],
            ),
            const SizedBox(height: 12),
            // Phone Bezel Stage
            Center(
              child: Container(
                padding: const EdgeInsets.fromLTRB(10, 14, 10, 14),
                decoration: BoxDecoration(
                  color: const Color(0xFF07090D),
                  borderRadius: BorderRadius.circular(26),
                  border: Border.all(color: const Color(0xFF2B354A), width: 3),
                ),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Container(
                      width: 60,
                      height: 5,
                      margin: const EdgeInsets.only(bottom: 8),
                      decoration: BoxDecoration(
                        color: const Color(0xFF1F2737),
                        borderRadius: BorderRadius.circular(99),
                      ),
                    ),
                    ConstrainedBox(
                      constraints: const BoxConstraints(maxHeight: 460, maxWidth: 320),
                      child: AspectRatio(
                        aspectRatio: (c.rotation == 90 || c.rotation == 270) ? 16 / 9 : 9 / 16,
                        child: LayoutBuilder(
                          builder: (context, constraints) {
                            final w = constraints.maxWidth;
                            final h = constraints.maxHeight;
                            return Listener(
                              onPointerDown: (ev) {
                                if (!c.inputUnlocked) return;
                                final nx = (ev.localPosition.dx / w).clamp(0.0, 1.0);
                                final ny = (ev.localPosition.dy / h).clamp(0.0, 1.0);
                                _downNorm = Offset(nx, ny);
                                _downTime = DateTime.now();
                              },
                              onPointerUp: (ev) {
                                if (!c.inputUnlocked || _downNorm == null) return;
                                final start = _downNorm!;
                                final dur = DateTime.now().difference(_downTime ?? DateTime.now()).inMilliseconds;
                                _downNorm = null;
                                final nx = (ev.localPosition.dx / w).clamp(0.0, 1.0);
                                final ny = (ev.localPosition.dy / h).clamp(0.0, 1.0);
                                _showRipple(ev.localPosition);
                                final dist = math.sqrt(math.pow(nx - start.dx, 2) + math.pow(ny - start.dy, 2));
                                if (dist < 0.025) {
                                  c.sendWs({
                                    'type': 'tap',
                                    'x': nx,
                                    'y': ny,
                                    'coordinate_space': 'normalized',
                                    'duration_ms': dur.clamp(40, 1200),
                                  });
                                } else {
                                  c.sendWs({
                                    'type': 'swipe',
                                    'start_x': start.dx,
                                    'start_y': start.dy,
                                    'end_x': nx,
                                    'end_y': ny,
                                    'coordinate_space': 'normalized',
                                    'duration_ms': dur.clamp(140, 1500),
                                  });
                                }
                              },
                              child: ClipRRect(
                                borderRadius: BorderRadius.circular(14),
                                child: Stack(
                                  fit: StackFit.expand,
                                  children: [
                                    Container(color: Colors.black),
                                    if (c.latestFrame != null)
                                      Image.memory(
                                        c.latestFrame!,
                                        gaplessPlayback: true,
                                        fit: BoxFit.contain,
                                      )
                                    else
                                      const Center(
                                        child: Text(
                                          '等待虚拟屏画面...',
                                          style: TextStyle(color: Colors.white54, fontSize: 12.5),
                                        ),
                                      ),
                                    if (_rippleLocal != null)
                                      Positioned(
                                        left: _rippleLocal!.dx - 14,
                                        top: _rippleLocal!.dy - 14,
                                        child: IgnorePointer(
                                          child: Container(
                                            width: 28,
                                            height: 28,
                                            decoration: BoxDecoration(
                                              shape: BoxShape.circle,
                                              color: const Color(0x4460A5FA),
                                              border: Border.all(color: const Color(0xFF60A5FA), width: 2),
                                            ),
                                          ),
                                        ),
                                      ),
                                  ],
                                ),
                              ),
                            );
                          },
                        ),
                      ),
                    ),
                  ],
                ),
              ),
            ),
            const SizedBox(height: 12),
            Wrap(
              spacing: 6,
              runSpacing: 6,
              alignment: WrapAlignment.center,
              children: [
                OutlinedButton(onPressed: () => c.sendWs({'type': 'keys', 'keys': ['BACK']}), child: const Text('◀ 返回')),
                OutlinedButton(onPressed: () => c.sendWs({'type': 'keys', 'keys': ['HOME']}), child: const Text('● 主页')),
                OutlinedButton(onPressed: () => c.sendWs({'type': 'keys', 'keys': ['RECENTS']}), child: const Text('■ 多任务')),
                OutlinedButton(onPressed: () => c.sendWs({'type': 'keys', 'keys': ['ENTER']}), child: const Text('↵ 回车')),
                OutlinedButton(onPressed: c.rotateDisplay, child: Text('⟳ ${c.rotation}°')),
                OutlinedButton(
                  onPressed: c.toggleScreenOff,
                  child: Text(c.screenOff ? '☀ 亮物理屏' : '☾ 熄物理屏'),
                ),
              ],
            ),
          ],
        ),
      ),
    );

    final sideControls = Column(
      children: [
        Card(
          child: Padding(
            padding: const EdgeInsets.all(14),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                const Text('文本输入（支持 Unicode / 中文）', style: TextStyle(fontWeight: FontWeight.w600)),
                const SizedBox(height: 10),
                Row(
                  children: [
                    Expanded(
                      child: TextField(
                        controller: _textCtrl,
                        onSubmitted: (_) => _sendText(),
                        decoration: const InputDecoration(hintText: '输入文字发送到虚拟屏...'),
                      ),
                    ),
                    const SizedBox(width: 8),
                    FilledButton(onPressed: _sendText, child: const Text('发送')),
                  ],
                ),
                CheckboxListTile(
                  value: _submitAfterText,
                  onChanged: (v) => setState(() => _submitAfterText = v ?? true),
                  title: const Text('发送后按回车 (Submit)', style: TextStyle(fontSize: 12.5)),
                  contentPadding: EdgeInsets.zero,
                  controlAffinity: ListTileControlAffinity.leading,
                  dense: true,
                ),
              ],
            ),
          ),
        ),
        const SizedBox(height: 12),
        Card(
          child: Padding(
            padding: const EdgeInsets.all(14),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                const Text('实时流控参数', style: TextStyle(fontWeight: FontWeight.w600)),
                const SizedBox(height: 8),
                Text('帧率: ${c.fps} FPS', style: const TextStyle(fontSize: 12.5)),
                Slider(
                  min: 1,
                  max: 15,
                  divisions: 14,
                  value: c.fps.toDouble(),
                  onChanged: (v) => c.setStreamQuality(newFps: v.round()),
                ),
                Text('JPEG 质量: ${c.quality}%', style: const TextStyle(fontSize: 12.5)),
                Slider(
                  min: 25,
                  max: 95,
                  divisions: 14,
                  value: c.quality.toDouble(),
                  onChanged: (v) => c.setStreamQuality(newQuality: v.round()),
                ),
              ],
            ),
          ),
        ),
        const SizedBox(height: 12),
        Card(
          child: Padding(
            padding: const EdgeInsets.all(14),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  mainAxisAlignment: MainAxisAlignment.spaceBetween,
                  children: [
                    const Text('应用启动器', style: TextStyle(fontWeight: FontWeight.w600)),
                    TextButton(
                      onPressed: () => c.refreshApps(query: _appSearchCtrl.text),
                      child: const Text('刷新'),
                    ),
                  ],
                ),
                TextField(
                  controller: _appSearchCtrl,
                  onChanged: (v) => c.refreshApps(query: v),
                  decoration: const InputDecoration(hintText: '搜索包名或应用名...'),
                ),
                const SizedBox(height: 8),
                SizedBox(
                  height: 180,
                  child: ListView.separated(
                    itemCount: c.apps.length,
                    separatorBuilder: (_, __) => const SizedBox(height: 6),
                    itemBuilder: (context, i) {
                      final app = c.apps[i];
                      return ListTile(
                        dense: true,
                        contentPadding: const EdgeInsets.symmetric(horizontal: 8),
                        title: Text(app.label, style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w600)),
                        subtitle: Text(
                          app.packageName,
                          style: const TextStyle(fontFamily: 'monospace', fontSize: 11),
                          overflow: TextOverflow.ellipsis,
                        ),
                        trailing: FilledButton.tonal(
                          onPressed: () async {
                            await c.launchApp(app.packageName);
                            if (!context.mounted) return;
                            ScaffoldMessenger.of(context).showSnackBar(
                              SnackBar(content: Text('已启动 ${app.label}')),
                            );
                          },
                          child: const Text('启动'),
                        ),
                      );
                    },
                  ),
                ),
              ],
            ),
          ),
        ),
        const SizedBox(height: 12),
        Card(
          child: Padding(
            padding: const EdgeInsets.all(14),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  mainAxisAlignment: MainAxisAlignment.spaceBetween,
                  children: [
                    const Text('虚拟屏诊断', style: TextStyle(fontWeight: FontWeight.w600)),
                    TextButton(onPressed: c.refreshDiagnostics, child: const Text('检测')),
                  ],
                ),
                Container(
                  width: double.infinity,
                  padding: const EdgeInsets.all(10),
                  decoration: BoxDecoration(
                    color: const Color(0xFF090C12),
                    borderRadius: BorderRadius.circular(8),
                  ),
                  child: SelectableText(
                    const JsonEncoder.withIndent('  ').convert(c.diagnostics),
                    style: const TextStyle(fontFamily: 'monospace', fontSize: 11),
                  ),
                ),
              ],
            ),
          ),
        ),
      ],
    );

    return SingleChildScrollView(
      padding: const EdgeInsets.all(16),
      child: wide
          ? Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Expanded(flex: 5, child: stage),
                const SizedBox(width: 16),
                Expanded(flex: 4, child: sideControls),
              ],
            )
          : Column(
              children: [
                stage,
                const SizedBox(height: 14),
                sideControls,
              ],
            ),
    );
  }
}
