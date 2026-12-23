import 'package:flutter/material.dart';

import '../services/app_controller.dart';
import '../theme/app_theme.dart';
import '../widgets/diff_viewer.dart';

class ApprovalsTab extends StatefulWidget {
  final AppController controller;

  const ApprovalsTab({super.key, required this.controller});

  @override
  State<ApprovalsTab> createState() => _ApprovalsTabState();
}

class _ApprovalsTabState extends State<ApprovalsTab> {
  String _filter = '';

  @override
  Widget build(BuildContext context) {
    final c = widget.controller;
    final items = c.approvals;

    return RefreshIndicator(
      onRefresh: () => c.refreshApprovals(statusFilter: _filter),
      child: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              for (final entry in const [
                ('', '全部'),
                ('PENDING_APPROVAL', '待审批'),
                ('EXECUTED', '已放行'),
                ('DENIED', '已拒绝'),
              ])
                ChoiceChip(
                  label: Text(entry.$2),
                  selected: _filter == entry.$1,
                  onSelected: (_) {
                    setState(() => _filter = entry.$1);
                    c.refreshApprovals(statusFilter: entry.$1);
                  },
                ),
            ],
          ),
          const SizedBox(height: 12),
          if (items.isEmpty)
            const Card(
              child: Padding(
                padding: EdgeInsets.all(20),
                child: Text('暂无审批记录。工作区外的文件写/改/删或提权命令将自动出现在此处。'),
              ),
            )
          else
            ...items.map((it) {
              final statusColor = it.isPending
                  ? AppTheme.warnColor
                  : (it.status == 'EXECUTED' || it.status == 'APPROVED')
                      ? AppTheme.okColor
                      : AppTheme.dangerColor;
              final progress = it.isPending ? (it.remainingSeconds / 180.0).clamp(0.0, 1.0) : 0.0;

              return Card(
                margin: const EdgeInsets.only(bottom: 12),
                child: Padding(
                  padding: const EdgeInsets.all(14),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Container(
                            padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
                            decoration: BoxDecoration(
                              color: statusColor.withAlpha(40),
                              borderRadius: BorderRadius.circular(99),
                            ),
                            child: Text(
                              it.status,
                              style: TextStyle(color: statusColor, fontSize: 11, fontWeight: FontWeight.bold),
                            ),
                          ),
                          const SizedBox(width: 8),
                          Text(it.action, style: const TextStyle(fontWeight: FontWeight.bold)),
                          const Spacer(),
                          Text(
                            it.isPending ? '剩余 ${it.remainingSeconds}s' : it.approvalId,
                            style: const TextStyle(fontFamily: 'monospace', fontSize: 11.5),
                          ),
                        ],
                      ),
                      const SizedBox(height: 8),
                      SelectableText(
                        it.target,
                        style: const TextStyle(fontFamily: 'monospace', fontSize: 12.5),
                      ),
                      if (it.reason != null && it.reason!.isNotEmpty) ...[
                        const SizedBox(height: 4),
                        Text('原因: ${it.reason}', style: Theme.of(context).textTheme.bodySmall),
                      ],
                      if (it.diffPreview != null && it.diffPreview!.isNotEmpty) ...[
                        const SizedBox(height: 8),
                        DiffViewer(diff: it.diffPreview!),
                      ],
                      if (it.isPending) ...[
                        const SizedBox(height: 8),
                        LinearProgressIndicator(value: progress, color: AppTheme.warnColor),
                        const SizedBox(height: 10),
                        Wrap(
                          spacing: 8,
                          runSpacing: 8,
                          children: [
                            FilledButton.tonal(
                              onPressed: () => c.decideApproval(it.approvalId, 'approve_once'),
                              child: const Text('仅此次放行'),
                            ),
                            if (it.canGrantSessionDir)
                              OutlinedButton(
                                onPressed: () => c.decideApproval(it.approvalId, 'approve_session_dir'),
                                child: const Text('放行该目录 (30m)'),
                              ),
                            OutlinedButton(
                              style: OutlinedButton.styleFrom(foregroundColor: AppTheme.dangerColor),
                              onPressed: () => c.decideApproval(it.approvalId, 'deny'),
                              child: const Text('拒绝'),
                            ),
                          ],
                        ),
                      ],
                    ],
                  ),
                ),
              );
            }),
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
                      const Text('临时目录授权 (Session Grants)', style: TextStyle(fontWeight: FontWeight.w600)),
                      TextButton(
                        onPressed: () => c.revokeSessionGrants(),
                        child: const Text('全部撤销', style: TextStyle(color: AppTheme.dangerColor)),
                      ),
                    ],
                  ),
                  if (c.sessionGrants.isEmpty)
                    Text('当前无临时目录授权（删除操作永不跳过审批）。', style: Theme.of(context).textTheme.bodySmall)
                  else
                    ...c.sessionGrants.map((g) => ListTile(
                          dense: true,
                          contentPadding: EdgeInsets.zero,
                          title: Text(g.directory, style: const TextStyle(fontFamily: 'monospace', fontSize: 12)),
                          subtitle: Text('剩余 ${g.remainingSeconds}s'),
                          trailing: TextButton(
                            onPressed: () => c.revokeSessionGrants(directory: g.directory),
                            child: const Text('撤销'),
                          ),
                        )),
                ],
              ),
            ),
          ),
        ],
      ),
    );
  }
}
