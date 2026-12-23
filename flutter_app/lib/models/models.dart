class ApprovalItem {
  final String approvalId;
  final String action;
  final String target;
  final String status;
  final String riskLevel;
  final String? reason;
  final String? diffPreview;
  final int remainingSeconds;
  final bool canGrantSessionDir;

  const ApprovalItem({
    required this.approvalId,
    required this.action,
    required this.target,
    required this.status,
    required this.riskLevel,
    this.reason,
    this.diffPreview,
    required this.remainingSeconds,
    required this.canGrantSessionDir,
  });

  bool get isPending => status == 'PENDING_APPROVAL';

  factory ApprovalItem.fromJson(Map<String, dynamic> j) {
    return ApprovalItem(
      approvalId: (j['approval_id'] ?? '').toString(),
      action: (j['action'] ?? '').toString(),
      target: (j['target'] ?? '').toString(),
      status: (j['status'] ?? 'PENDING_APPROVAL').toString(),
      riskLevel: (j['risk_level'] ?? 'medium').toString(),
      reason: j['reason']?.toString(),
      diffPreview: j['diff_preview']?.toString(),
      remainingSeconds: (j['remaining_seconds'] as num?)?.toInt() ?? 0,
      canGrantSessionDir: j['can_grant_session_dir'] == true,
    );
  }
}

class SessionGrant {
  final String directory;
  final int remainingSeconds;

  const SessionGrant({required this.directory, required this.remainingSeconds});

  factory SessionGrant.fromJson(Map<String, dynamic> j) {
    return SessionGrant(
      directory: (j['directory'] ?? '').toString(),
      remainingSeconds: (j['remaining_seconds'] as num?)?.toInt() ?? 0,
    );
  }
}

class FsEntry {
  final String name;
  final String path;
  final bool isDir;
  final int size;

  const FsEntry({
    required this.name,
    required this.path,
    required this.isDir,
    required this.size,
  });

  factory FsEntry.fromJson(Map<String, dynamic> j) {
    return FsEntry(
      name: (j['name'] ?? '').toString(),
      path: (j['path'] ?? '').toString(),
      isDir: j['is_dir'] == true,
      size: (j['size'] as num?)?.toInt() ?? 0,
    );
  }
}

class AuditEntry {
  final double ts;
  final String eventType;
  final String toolName;
  final String status;
  final int latencyMs;
  final String summary;

  const AuditEntry({
    required this.ts,
    required this.eventType,
    required this.toolName,
    required this.status,
    required this.latencyMs,
    required this.summary,
  });

  factory AuditEntry.fromJson(Map<String, dynamic> j) {
    return AuditEntry(
      ts: (j['ts'] as num?)?.toDouble() ?? 0,
      eventType: (j['event_type'] ?? '').toString(),
      toolName: (j['tool_name'] ?? '').toString(),
      status: (j['status'] ?? '').toString(),
      latencyMs: (j['latency_ms'] as num?)?.toInt() ?? 0,
      summary: (j['summary'] ?? '').toString(),
    );
  }
}

class AppItem {
  final String packageName;
  final String label;

  const AppItem({required this.packageName, required this.label});

  factory AppItem.fromJson(Map<String, dynamic> j) {
    return AppItem(
      packageName: (j['package_name'] ?? '').toString(),
      label: (j['label'] ?? j['package_name'] ?? '').toString(),
    );
  }
}

class TunnelStatus {
  final String state;
  final String mode;
  final String publicUrl;
  final String? lastError;

  const TunnelStatus({
    required this.state,
    required this.mode,
    required this.publicUrl,
    this.lastError,
  });

  bool get isRunning => state == 'running';

  factory TunnelStatus.fromJson(Map<String, dynamic> j) {
    return TunnelStatus(
      state: (j['state'] ?? 'stopped').toString(),
      mode: (j['mode'] ?? 'quick').toString(),
      publicUrl: (j['public_url'] ?? '').toString(),
      lastError: j['last_error']?.toString(),
    );
  }
}
