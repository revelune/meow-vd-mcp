import 'package:flutter/material.dart';

import '../models/models.dart';
import '../services/app_controller.dart';
import '../theme/app_theme.dart';

class FilesTab extends StatefulWidget {
  final AppController controller;

  const FilesTab({super.key, required this.controller});

  @override
  State<FilesTab> createState() => _FilesTabState();
}

class _FilesTabState extends State<FilesTab> {
  final _pathCtrl = TextEditingController(text: '.');
  final _editorCtrl = TextEditingController();
  String _currentPath = '.';
  bool _insideWorkspace = true;
  List<FsEntry> _entries = [];
  String? _openFilePath;
  bool _loading = false;

  @override
  void initState() {
    super.initState();
    _loadDir('.');
  }

  @override
  void dispose() {
    _pathCtrl.dispose();
    _editorCtrl.dispose();
    super.dispose();
  }

  Future<void> _loadDir(String path) async {
    setState(() => _loading = true);
    try {
      final data = await widget.controller.api.getJson('/api/fs/list?path=${Uri.encodeQueryComponent(path)}');
      if (!mounted) return;
      setState(() {
        _currentPath = (data['path'] ?? path).toString();
        _pathCtrl.text = _currentPath;
        _insideWorkspace = data['inside_workspace'] == true;
        _entries = ((data['entries'] as List?) ?? [])
            .whereType<Map<String, dynamic>>()
            .map(FsEntry.fromJson)
            .toList();
      });
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text('读取目录失败: $e')));
      }
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<void> _openFile(String path) async {
    try {
      final data = await widget.controller.api.getJson('/api/fs/read?path=${Uri.encodeQueryComponent(path)}');
      if (!mounted) return;
      setState(() {
        _openFilePath = (data['path'] ?? path).toString();
        _editorCtrl.text = (data['content'] ?? '').toString();
      });
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text('读取文件失败: $e')));
      }
    }
  }

  Future<void> _saveFile() async {
    if (_openFilePath == null) return;
    try {
      final res = await widget.controller.api.postJson('/api/fs/write', {
        'path': _openFilePath,
        'content': _editorCtrl.text,
      });
      if (!mounted) return;
      final pending = res['status'] == 'PENDING_APPROVAL';
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text(pending ? '文件在工作区外，已提交人工审批队列' : '文件已保存')),
      );
      if (!pending) _loadDir(_currentPath);
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text('保存失败: $e')));
      }
    }
  }

  Future<void> _deleteFile() async {
    if (_openFilePath == null) return;
    try {
      final res = await widget.controller.api.postJson('/api/fs/delete', {'path': _openFilePath});
      if (!mounted) return;
      final pending = res['status'] == 'PENDING_APPROVAL';
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text(pending ? '删除工作区外文件已提交审批队列' : '文件已删除')),
      );
      if (!pending) {
        setState(() {
          _openFilePath = null;
          _editorCtrl.clear();
        });
        _loadDir(_currentPath);
      }
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text('删除失败: $e')));
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final wide = MediaQuery.of(context).size.width >= 900;

    final listCard = Card(
      child: Column(
        children: [
          if (_loading) const LinearProgressIndicator(minHeight: 2),
          Expanded(
            child: ListView.builder(
              itemCount: _entries.length,
              itemBuilder: (context, i) {
                final ent = _entries[i];
                return ListTile(
                  dense: true,
                  leading: Icon(ent.isDir ? Icons.folder : Icons.description_outlined, size: 20),
                  title: Text(ent.name, overflow: TextOverflow.ellipsis),
                  trailing: Text(
                    ent.isDir ? 'DIR' : '${ent.size} B',
                    style: const TextStyle(fontFamily: 'monospace', fontSize: 11),
                  ),
                  onTap: () => ent.isDir ? _loadDir(ent.path) : _openFile(ent.path),
                );
              },
            ),
          ),
        ],
      ),
    );

    final editorCard = Card(
      child: Padding(
        padding: const EdgeInsets.all(12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Row(
              children: [
                Expanded(
                  child: Text(
                    _openFilePath ?? '点击左侧文件以查看或编辑',
                    style: const TextStyle(fontFamily: 'monospace', fontSize: 12),
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
                FilledButton.tonal(
                  onPressed: _openFilePath == null ? null : _saveFile,
                  child: const Text('保存'),
                ),
                const SizedBox(width: 6),
                OutlinedButton(
                  style: OutlinedButton.styleFrom(foregroundColor: AppTheme.dangerColor),
                  onPressed: _openFilePath == null ? null : _deleteFile,
                  child: const Text('删除'),
                ),
              ],
            ),
            const SizedBox(height: 8),
            Expanded(
              child: TextField(
                controller: _editorCtrl,
                maxLines: null,
                expands: true,
                textAlignVertical: TextAlignVertical.top,
                style: const TextStyle(fontFamily: 'monospace', fontSize: 12),
                decoration: const InputDecoration(hintText: '文件内容...'),
              ),
            ),
          ],
        ),
      ),
    );

    return Padding(
      padding: const EdgeInsets.all(16),
      child: Column(
        children: [
          Card(
            child: Padding(
              padding: const EdgeInsets.all(12),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      Expanded(
                        child: TextField(
                          controller: _pathCtrl,
                          onSubmitted: _loadDir,
                          style: const TextStyle(fontFamily: 'monospace', fontSize: 12.5),
                        ),
                      ),
                      const SizedBox(width: 8),
                      FilledButton(onPressed: () => _loadDir(_pathCtrl.text), child: const Text('打开')),
                      const SizedBox(width: 6),
                      OutlinedButton(
                        onPressed: () {
                          final parts = _currentPath.replaceAll(RegExp(r'/+$'), '').split('/');
                          if (parts.isNotEmpty) parts.removeLast();
                          _loadDir(parts.isEmpty || (parts.length == 1 && parts.first.isEmpty) ? '/' : parts.join('/'));
                        },
                        child: const Text('上级'),
                      ),
                    ],
                  ),
                  const SizedBox(height: 8),
                  Wrap(
                    spacing: 8,
                    runSpacing: 6,
                    crossAxisAlignment: WrapCrossAlignment.center,
                    children: [
                      Container(
                        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
                        decoration: BoxDecoration(
                          color: (_insideWorkspace ? AppTheme.okColor : AppTheme.warnColor).withAlpha(40),
                          borderRadius: BorderRadius.circular(99),
                        ),
                        child: Text(
                          _insideWorkspace ? 'IN WORKSPACE · 自由读写' : 'OUTSIDE WORKSPACE · 写入需审批',
                          style: TextStyle(
                            fontSize: 11.5,
                            fontWeight: FontWeight.w600,
                            color: _insideWorkspace ? AppTheme.okColor : AppTheme.warnColor,
                          ),
                        ),
                      ),
                      ActionChip(label: const Text('默认工作区'), onPressed: () => _loadDir('.')),
                      ActionChip(label: const Text('/'), onPressed: () => _loadDir('/')),
                    ],
                  ),
                ],
              ),
            ),
          ),
          const SizedBox(height: 12),
          Expanded(
            child: wide
                ? Row(
                    children: [
                      Expanded(flex: 4, child: listCard),
                      const SizedBox(width: 12),
                      Expanded(flex: 5, child: editorCard),
                    ],
                  )
                : Column(
                    children: [
                      Expanded(child: listCard),
                      const SizedBox(height: 10),
                      Expanded(child: editorCard),
                    ],
                  ),
          ),
        ],
      ),
    );
  }
}
