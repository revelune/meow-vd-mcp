import 'package:flutter/material.dart';

import '../services/app_controller.dart';
import '../theme/app_theme.dart';
import '../widgets/approval_banner.dart';
import 'approvals_tab.dart';
import 'files_tab.dart';
import 'hooks_tab.dart';
import 'screen_tab.dart';
import 'terminal_tab.dart';
import 'tunnel_tab.dart';

class HomeShell extends StatefulWidget {
  final AppController controller;

  const HomeShell({super.key, required this.controller});

  @override
  State<HomeShell> createState() => _HomeShellState();
}

class _HomeShellState extends State<HomeShell> {
  int _tabIndex = 0;

  static const _titles = [
    '虚拟屏幕控制台',
    '人工审批中心 (HITL)',
    '文件系统与工作区沙箱',
    'Shell 终端与实时审计',
    '公网穿透 & 极速采集',
    'Hook 测试实验室',
  ];

  void _selectTab(int idx) {
    setState(() => _tabIndex = idx);
    if (idx == 1) widget.controller.refreshApprovals();
    if (idx == 3) widget.controller.refreshAudit();
    if (idx == 4) {
      widget.controller.refreshSystemInfo();
      widget.controller.collectFastTunnelInfo();
    }
    if (idx == 5) widget.controller.refreshHookEvents();
  }

  @override
  Widget build(BuildContext context) {
    final c = widget.controller;
    final wide = MediaQuery.of(context).size.width >= 900;

    final pages = [
      ScreenTab(controller: c),
      ApprovalsTab(controller: c),
      FilesTab(controller: c),
      TerminalTab(controller: c),
      TunnelTab(controller: c),
      HooksTab(controller: c),
    ];

    return Scaffold(
      appBar: AppBar(
        title: Row(
          children: [
            Text(_titles[_tabIndex], style: const TextStyle(fontSize: 16, fontWeight: FontWeight.w600)),
            const SizedBox(width: 10),
            Container(
              width: 8,
              height: 8,
              decoration: BoxDecoration(
                shape: BoxShape.circle,
                color: c.wsLive ? AppTheme.okColor : AppTheme.warnColor,
              ),
            ),
            if (wide) ...[
              const SizedBox(width: 10),
              Chip(
                label: Text(c.standaloneMode ? '本机独立模式' : 'Driver: ${c.driverName}', style: const TextStyle(fontSize: 11.5)),
                visualDensity: VisualDensity.compact,
              ),
            ],
          ],
        ),
        actions: [
          IconButton(
            tooltip: '切换深浅色',
            icon: Icon(c.darkMode ? Icons.light_mode_outlined : Icons.dark_mode_outlined),
            onPressed: c.toggleTheme,
          ),
          IconButton(
            tooltip: '刷新状态',
            icon: const Icon(Icons.refresh),
            onPressed: () {
              c.refreshSystemInfo();
              c.refreshDiagnostics();
              c.refreshApprovals();
              c.refreshHookEvents();
            },
          ),
          IconButton(
            tooltip: '断开连接',
            icon: const Icon(Icons.logout),
            onPressed: c.disconnect,
          ),
        ],
      ),
      body: Row(
        children: [
          if (wide)
            NavigationRail(
              selectedIndex: _tabIndex,
              onDestinationSelected: _selectTab,
              labelType: NavigationRailLabelType.all,
              destinations: [
                const NavigationRailDestination(
                  icon: Icon(Icons.smartphone_outlined),
                  selectedIcon: Icon(Icons.smartphone),
                  label: Text('虚拟屏'),
                ),
                NavigationRailDestination(
                  icon: Badge(
                    isLabelVisible: c.pendingApprovals > 0,
                    label: Text('${c.pendingApprovals}'),
                    child: const Icon(Icons.verified_user_outlined),
                  ),
                  selectedIcon: Badge(
                    isLabelVisible: c.pendingApprovals > 0,
                    label: Text('${c.pendingApprovals}'),
                    child: const Icon(Icons.verified_user),
                  ),
                  label: const Text('审批'),
                ),
                const NavigationRailDestination(
                  icon: Icon(Icons.folder_outlined),
                  selectedIcon: Icon(Icons.folder),
                  label: Text('文件'),
                ),
                const NavigationRailDestination(
                  icon: Icon(Icons.terminal_outlined),
                  selectedIcon: Icon(Icons.terminal),
                  label: Text('终端'),
                ),
                const NavigationRailDestination(
                  icon: Icon(Icons.public_outlined),
                  selectedIcon: Icon(Icons.public),
                  label: Text('隧道'),
                ),
                const NavigationRailDestination(
                  icon: Icon(Icons.bug_report_outlined),
                  selectedIcon: Icon(Icons.bug_report),
                  label: Text('Hook'),
                ),
              ],
            ),
          if (wide) const VerticalDivider(width: 1),
          Expanded(
            child: Column(
              children: [
                ApprovalBanner(
                  pendingCount: c.pendingApprovals,
                  onTap: () => _selectTab(1),
                ),
                Expanded(
                  child: IndexedStack(index: _tabIndex, children: pages),
                ),
              ],
            ),
          ),
        ],
      ),
      bottomNavigationBar: wide
          ? null
          : NavigationBar(
              selectedIndex: _tabIndex,
              onDestinationSelected: _selectTab,
              destinations: [
                const NavigationDestination(icon: Icon(Icons.smartphone_outlined), label: '屏幕'),
                NavigationDestination(
                  icon: Badge(
                    isLabelVisible: c.pendingApprovals > 0,
                    label: Text('${c.pendingApprovals}'),
                    child: const Icon(Icons.verified_user_outlined),
                  ),
                  label: '审批',
                ),
                const NavigationDestination(icon: Icon(Icons.folder_outlined), label: '文件'),
                const NavigationDestination(icon: Icon(Icons.terminal_outlined), label: '终端'),
                const NavigationDestination(icon: Icon(Icons.public_outlined), label: '隧道'),
                const NavigationDestination(icon: Icon(Icons.bug_report_outlined), label: 'Hook'),
              ],
            ),
    );
  }
}
