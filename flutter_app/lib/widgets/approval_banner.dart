import 'package:flutter/material.dart';

import '../theme/app_theme.dart';

class ApprovalBanner extends StatelessWidget {
  final int pendingCount;
  final VoidCallback onTap;

  const ApprovalBanner({
    super.key,
    required this.pendingCount,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    if (pendingCount <= 0) return const SizedBox.shrink();
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 10),
      decoration: const BoxDecoration(
        gradient: LinearGradient(
          colors: [Color(0x33F59E0B), Color(0x33EF4444)],
        ),
        border: Border(
          bottom: BorderSide(color: Color(0x73F59E0B)),
        ),
      ),
      child: Row(
        children: [
          Container(
            width: 10,
            height: 10,
            decoration: const BoxDecoration(
              color: AppTheme.warnColor,
              shape: BoxShape.circle,
            ),
          ),
          const SizedBox(width: 10),
          Expanded(
            child: Text(
              '有 $pendingCount 项工作区外写入或提权命令等待审批',
              style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 13),
            ),
          ),
          FilledButton.tonal(
            onPressed: onTap,
            style: FilledButton.styleFrom(
              backgroundColor: AppTheme.warnColor,
              foregroundColor: Colors.black,
              visualDensity: VisualDensity.compact,
            ),
            child: const Text('立即处理'),
          ),
        ],
      ),
    );
  }
}
