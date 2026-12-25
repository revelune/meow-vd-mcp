package com.meowvd.studio.model

enum class ApprovalDecision {
    APPROVE_ONCE,
    APPROVE_SESSION,
    DENY
}

data class PendingApproval(
    val id: String,
    val toolName: String,
    val summary: String,
    val riskLevel: String,
    val createdAtMs: Long
)

data class AuditEntry(
    val id: String,
    val tsMs: Long,
    val tool: String,
    val status: String,
    val detail: String
)

data class HookEvent(
    val tsMs: Long,
    val pkg: String,
    val kind: String,
    val summary: String,
    val payloadJson: String
)

data class DisplayMetrics(
    val running: Boolean = false,
    val displayId: Int = -1,
    val width: Int = 720,
    val height: Int = 1280,
    val dpi: Int = 240,
    val rotation: Int = 0,
    val fps: Int = 0,
    val latencyMs: Long = 0,
    val backend: String = "stopped"
)
