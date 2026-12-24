package com.meowvd.studio.net

import com.meowvd.studio.model.ApprovalDecision
import com.meowvd.studio.model.AuditEntry
import com.meowvd.studio.model.HookEvent
import com.meowvd.studio.model.PendingApproval
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

/**
 * Pure Kotlin embedded MCP Streamable HTTP (2025-03-26) + WebSocket control server
 * backed by Ktor CIO with constant-time Bearer auth, HITL blocking approval gate,
 * sandboxed FS tools, and LSPosed hook event ingestion.
 */
class McpServerEngine(
    private val daemon: VdDaemonClient,
    private val sandboxRootProvider: () -> File,
    private val bearerTokenProvider: () -> String,
    private val allowProxiedProvider: () -> Boolean,
    private val targetFpsProvider: () -> Int,
    private val targetQualityProvider: () -> Int,
    private val shellExecutor: suspend (String) -> Pair<Int, String>
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val sessions = ConcurrentHashMap.newKeySet<String>()
    private val sessionApprovedTools = ConcurrentHashMap.newKeySet<String>()
    private val pendingDeferreds = ConcurrentHashMap<String, Pair<PendingApproval, CompletableDeferred<ApprovalDecision>>>()

    private val _pendingApprovals = MutableStateFlow<List<PendingApproval>>(emptyList())
    val pendingApprovals: StateFlow<List<PendingApproval>> = _pendingApprovals.asStateFlow()

    private val _auditLog = MutableStateFlow<List<AuditEntry>>(emptyList())
    val auditLog: StateFlow<List<AuditEntry>> = _auditLog.asStateFlow()

    private val _hookEvents = MutableStateFlow<List<HookEvent>>(emptyList())
    val hookEvents: StateFlow<List<HookEvent>> = _hookEvents.asStateFlow()

    @Synchronized
    fun start(port: Int, host: String = "0.0.0.0") {
        if (server != null) return
        val instance = embeddedServer(CIO, host = host, port = port) {
            install(WebSockets) {
                pingPeriod = 15.seconds
                timeout = 30.seconds
                maxFrameSize = MAX_WS_FRAME_BYTES
                masking = false
            }
            routing {
                get("/healthz") {
                    val alive = daemon.isAlive()
                    val body = buildJsonObject {
                        put("ok", true)
                        put("service", "meow-vd-studio")
                        put("protocol", MCP_PROTOCOL_VERSION)
                        put("daemonAlive", alive)
                    }
                    call.respondText(body.toString(), ContentType.Application.Json, HttpStatusCode.OK)
                }

                post("/api/hooks/events") {
                    if (!isLoopback(call) || hasForwardingHeaders(call)) {
                        call.respond(HttpStatusCode.Forbidden, "Direct loopback only")
                        return@post
                    }
                    val raw = runCatching { call.receiveText() }.getOrDefault("")
                    runCatching {
                        val obj = json.parseToJsonElement(raw).jsonObject
                        val ev = HookEvent(
                            tsMs = obj["ts"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                                ?: System.currentTimeMillis(),
                            pkg = obj["package"]?.jsonPrimitive?.contentOrNull ?: "unknown",
                            kind = obj["kind"]?.jsonPrimitive?.contentOrNull ?: "event",
                            summary = obj["summary"]?.jsonPrimitive?.contentOrNull ?: "",
                            payloadJson = obj["data"]?.toString() ?: "{}"
                        )
                        _hookEvents.update { current -> (listOf(ev) + current).take(MAX_HOOK_EVENTS) }
                    }
                    call.respondText("""{"ok":true}""", ContentType.Application.Json, HttpStatusCode.OK)
                }

                post("/mcp") {
                    if (!authorize(call)) return@post
                    val rawBody = runCatching { call.receiveText() }.getOrDefault("")
                    val req = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull()
                    if (req == null) {
                        call.respondText(
                            jsonRpcError(JsonNull, -32700, "Parse error").toString(),
                            ContentType.Application.Json,
                            HttpStatusCode.BadRequest
                        )
                        return@post
                    }

                    val id = req["id"] ?: JsonNull
                    val method = req["method"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val params = req["params"] as? JsonObject ?: buildJsonObject {}

                    if (method == "notifications/initialized" || method.startsWith("notifications/")) {
                        call.respond(HttpStatusCode.Accepted)
                        return@post
                    }

                    when (method) {
                        "initialize" -> {
                            val sessionId = UUID.randomUUID().toString()
                            sessions.add(sessionId)
                            call.response.header("Mcp-Session-Id", sessionId)
                            val result = buildJsonObject {
                                put("protocolVersion", MCP_PROTOCOL_VERSION)
                                put("capabilities", buildJsonObject {
                                    put("tools", buildJsonObject { put("listChanged", false) })
                                })
                                put("serverInfo", buildJsonObject {
                                    put("name", "meow-vd-studio")
                                    put("version", "2.1.0")
                                })
                            }
                            call.respondText(
                                jsonRpcResult(id, result).toString(),
                                ContentType.Application.Json,
                                HttpStatusCode.OK
                            )
                        }

                        "ping" -> {
                            call.respondText(
                                jsonRpcResult(id, buildJsonObject {}).toString(),
                                ContentType.Application.Json,
                                HttpStatusCode.OK
                            )
                        }

                        "tools/list" -> {
                            val result = buildJsonObject { put("tools", toolSchemas()) }
                            call.respondText(
                                jsonRpcResult(id, result).toString(),
                                ContentType.Application.Json,
                                HttpStatusCode.OK
                            )
                        }

                        "tools/call" -> {
                            val toolName = params["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            val arguments = params["arguments"] as? JsonObject ?: buildJsonObject {}
                            val toolResp = executeTool(toolName, arguments)
                            call.respondText(
                                jsonRpcResult(id, toolResp).toString(),
                                ContentType.Application.Json,
                                HttpStatusCode.OK
                            )
                        }

                        else -> {
                            call.respondText(
                                jsonRpcError(id, -32601, "Method not found: $method").toString(),
                                ContentType.Application.Json,
                                HttpStatusCode.OK
                            )
                        }
                    }
                }

                delete("/mcp") {
                    if (!authorize(call)) return@delete
                    val sid = call.request.header("Mcp-Session-Id")
                    if (!sid.isNullOrBlank()) sessions.remove(sid)
                    call.respond(HttpStatusCode.NoContent)
                }

                webSocket("/ws/control") {
                    val tokenParam = call.request.queryParameters["token"]
                    val headerToken = extractBearer(call.request.header(HttpHeaders.Authorization))
                    val supplied = headerToken ?: tokenParam
                    if (!allowProxiedProvider() && hasForwardingHeaders(call)) {
                        close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Proxied requests disabled"))
                        return@webSocket
                    }
                    if (!isTokenValid(supplied)) {
                        close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Unauthorized"))
                        return@webSocket
                    }

                    val streamerJob: Job = launch(Dispatchers.IO) {
                        while (isActive) {
                            val fps = targetFpsProvider().coerceIn(1, 30)
                            val frameDelayMs = (1000L / fps).coerceAtLeast(33L)
                            val t0 = System.currentTimeMillis()
                            runCatching {
                                val shot = daemon.captureScreenshot(
                                    format = "jpeg",
                                    quality = targetQualityProvider(),
                                    maxDimension = 960
                                )
                                send(Frame.Binary(true, shot.jpegBytes))
                            }
                            val elapsed = System.currentTimeMillis() - t0
                            val sleepMs = (frameDelayMs - elapsed).coerceAtLeast(16L)
                            delay(sleepMs)
                        }
                    }

                    try {
                        for (frame in incoming) {
                            if (frame is Frame.Text) {
                                handleWsCommand(frame.readText())
                            }
                        }
                    } finally {
                        streamerJob.cancel()
                    }
                }
            }
        }
        instance.start(wait = false)
        server = instance
        _running.value = true
    }

    @Synchronized
    fun stop() {
        runCatching { server?.stop(500, 1500) }
        server = null
        _running.value = false
        sessions.clear()
        sessionApprovedTools.clear()
        for ((_, pair) in pendingDeferreds) {
            pair.second.complete(ApprovalDecision.DENY)
        }
        pendingDeferreds.clear()
        _pendingApprovals.value = emptyList()
    }

    fun resolveApproval(id: String, decision: ApprovalDecision) {
        val entry = pendingDeferreds.remove(id) ?: return
        val effectiveDecision = if (decision == ApprovalDecision.APPROVE_SESSION &&
            entry.first.toolName in NEVER_SESSION_APPROVE_TOOLS
        ) {
            ApprovalDecision.APPROVE_ONCE
        } else {
            if (decision == ApprovalDecision.APPROVE_SESSION) {
                sessionApprovedTools.add(entry.first.toolName)
            }
            decision
        }
        entry.second.complete(effectiveDecision)
        _pendingApprovals.value = pendingDeferreds.values.map { it.first }.sortedBy { it.createdAtMs }
    }

    fun clearAuditLog() {
        _auditLog.value = emptyList()
    }

    fun clearHookEvents() {
        _hookEvents.value = emptyList()
    }

    private suspend fun handleWsCommand(raw: String) {
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
        when (obj["action"]?.jsonPrimitive?.contentOrNull) {
            "tap" -> {
                val x = obj["x"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: return
                val y = obj["y"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: return
                runCatching { daemon.tap(x, y) }
            }
            "swipe" -> {
                val sx = obj["start_x"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: return
                val sy = obj["start_y"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: return
                val ex = obj["end_x"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: return
                val ey = obj["end_y"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: return
                val dur = obj["duration_ms"]?.jsonPrimitive?.intOrNull ?: 300
                runCatching { daemon.swipe(sx, sy, ex, ey, dur) }
            }
            "keys" -> {
                val keys = obj["keys"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: return
                runCatching { daemon.sendKeys(keys) }
            }
            "text" -> {
                val text = obj["text"]?.jsonPrimitive?.contentOrNull ?: return
                runCatching { daemon.typeText(text) }
            }
        }
    }

    private suspend fun executeTool(name: String, args: JsonObject): JsonObject {
        return try {
            when (name) {
                "display_create_or_get" -> {
                    val res = daemon.createOrGetDisplay(
                        width = args["width"]?.jsonPrimitive?.intOrNull ?: 720,
                        height = args["height"]?.jsonPrimitive?.intOrNull ?: 1280,
                        dpi = args["dpi"]?.jsonPrimitive?.intOrNull ?: 240,
                        backend = args["backend"]?.jsonPrimitive?.contentOrNull ?: "auto",
                        recreate = args["recreate"]?.jsonPrimitive?.booleanOrNull ?: false
                    )
                    recordAudit(name, "ok", "display ready")
                    textToolResult(res.toString())
                }

                "display_set_mode" -> {
                    val res = daemon.setDisplayMode(
                        rotation = args["rotation"]?.jsonPrimitive?.intOrNull,
                        screenOff = args["screen_off"]?.jsonPrimitive?.booleanOrNull,
                        keepAwake = args["keep_awake"]?.jsonPrimitive?.booleanOrNull
                    )
                    recordAudit(name, "ok", res.toString())
                    textToolResult(res.toString())
                }

                "display_screenshot" -> {
                    val shot = daemon.captureScreenshot(
                        format = args["format"]?.jsonPrimitive?.contentOrNull ?: "jpeg",
                        quality = args["quality"]?.jsonPrimitive?.intOrNull ?: targetQualityProvider(),
                        maxDimension = args["max_dimension"]?.jsonPrimitive?.intOrNull ?: 1280
                    )
                    val b64 = Base64.getEncoder().encodeToString(shot.jpegBytes)
                    recordAudit(name, "ok", "${shot.width}x${shot.height} (${shot.jpegBytes.size}B)")
                    buildJsonObject {
                        put("content", buildJsonArray {
                            add(buildJsonObject {
                                put("type", "image")
                                put("data", b64)
                                put("mimeType", "image/${shot.format}")
                            })
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", """{"width":${shot.width},"height":${shot.height},"rotation":${shot.rotation},"bytes":${shot.jpegBytes.size}}""")
                            })
                        })
                    }
                }

                "display_ui_tree" -> {
                    val res = daemon.uiTree(
                        maxDepth = args["max_depth"]?.jsonPrimitive?.intOrNull ?: 12,
                        includeInvisible = args["include_invisible"]?.jsonPrimitive?.booleanOrNull ?: false
                    )
                    recordAudit(name, "ok", "ui_tree dumped")
                    textToolResult(res.toString())
                }

                "display_diagnostics" -> {
                    val res = daemon.diagnostics()
                    recordAudit(name, "ok", "diagnostics")
                    textToolResult(res.toString())
                }

                "input_tap" -> {
                    val x = args["x"]?.jsonPrimitive?.doubleOrNull?.toFloat()
                        ?: return errorToolResult("Missing x")
                    val y = args["y"]?.jsonPrimitive?.doubleOrNull?.toFloat()
                        ?: return errorToolResult("Missing y")
                    val res = daemon.tap(
                        x = x,
                        y = y,
                        durationMs = args["duration_ms"]?.jsonPrimitive?.intOrNull ?: 50,
                        count = args["count"]?.jsonPrimitive?.intOrNull ?: 1
                    )
                    recordAudit(name, "ok", "tap(${x.toInt()},${y.toInt()})")
                    textToolResult(res.toString())
                }

                "input_swipe" -> {
                    val sx = args["start_x"]?.jsonPrimitive?.doubleOrNull?.toFloat()
                        ?: return errorToolResult("Missing start_x")
                    val sy = args["start_y"]?.jsonPrimitive?.doubleOrNull?.toFloat()
                        ?: return errorToolResult("Missing start_y")
                    val ex = args["end_x"]?.jsonPrimitive?.doubleOrNull?.toFloat()
                        ?: return errorToolResult("Missing end_x")
                    val ey = args["end_y"]?.jsonPrimitive?.doubleOrNull?.toFloat()
                        ?: return errorToolResult("Missing end_y")
                    val res = daemon.swipe(
                        startX = sx,
                        startY = sy,
                        endX = ex,
                        endY = ey,
                        durationMs = args["duration_ms"]?.jsonPrimitive?.intOrNull ?: 300,
                        steps = args["steps"]?.jsonPrimitive?.intOrNull ?: 15
                    )
                    recordAudit(name, "ok", "swipe(${sx.toInt()},${sy.toInt()}->${ex.toInt()},${ey.toInt()})")
                    textToolResult(res.toString())
                }

                "input_keys" -> {
                    val keys = args["keys"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
                        ?: return errorToolResult("Missing keys array")
                    val res = daemon.sendKeys(keys, args["interval_ms"]?.jsonPrimitive?.intOrNull ?: 40)
                    recordAudit(name, "ok", "keys=${keys.joinToString(",")}")
                    textToolResult(res.toString())
                }

                "input_text" -> {
                    val text = args["text"]?.jsonPrimitive?.contentOrNull
                        ?: return errorToolResult("Missing text")
                    val res = daemon.typeText(
                        text = text,
                        submit = args["submit"]?.jsonPrimitive?.booleanOrNull ?: false,
                        clearFirst = args["clear_first"]?.jsonPrimitive?.booleanOrNull ?: false
                    )
                    recordAudit(name, "ok", "text(${text.length} chars)")
                    textToolResult(res.toString())
                }

                "app_list" -> {
                    val res = daemon.listApps(
                        query = args["query"]?.jsonPrimitive?.contentOrNull ?: "",
                        includeSystem = args["include_system"]?.jsonPrimitive?.booleanOrNull ?: false,
                        limit = args["limit"]?.jsonPrimitive?.intOrNull ?: 100
                    )
                    recordAudit(name, "ok", "app_list")
                    textToolResult(res.toString())
                }

                "app_launch" -> {
                    val pkg = args["package_name"]?.jsonPrimitive?.contentOrNull
                        ?: return errorToolResult("Missing package_name")
                    val res = daemon.launchApp(
                        packageName = pkg,
                        activity = args["activity"]?.jsonPrimitive?.contentOrNull,
                        forceStopFirst = args["force_stop_first"]?.jsonPrimitive?.booleanOrNull ?: false,
                        excludeFromRecents = args["exclude_from_recents"]?.jsonPrimitive?.booleanOrNull ?: true
                    )
                    recordAudit(name, "ok", "launch $pkg")
                    textToolResult(res.toString())
                }

                "app_pin" -> {
                    val pkg = args["package_name"]?.jsonPrimitive?.contentOrNull
                        ?: return errorToolResult("Missing package_name")
                    val pinned = args["pinned"]?.jsonPrimitive?.booleanOrNull ?: true
                    val res = daemon.pinApp(pkg, pinned)
                    recordAudit(name, "ok", "pin $pkg=$pinned")
                    textToolResult(res.toString())
                }

                "shell_exec" -> {
                    val cmd = args["command"]?.jsonPrimitive?.contentOrNull
                        ?: return errorToolResult("Missing command")
                    val decision = requestApproval(name, "执行 Shell 命令（仅允许单次审批）:\n$cmd", "HIGH")
                    if (decision == ApprovalDecision.DENY) {
                        recordAudit(name, "denied", cmd.take(80))
                        return errorToolResult("User denied shell_exec")
                    }
                    val (code, out) = shellExecutor(cmd)
                    recordAudit(name, "ok(exit=$code)", cmd.take(80))
                    val payload = buildJsonObject {
                        put("exit_code", code)
                        put("output", out)
                    }
                    textToolResult(payload.toString())
                }

                "fs_list" -> {
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull ?: "."
                    val target = resolveSandboxedFile(rel)
                    if (!target.exists() || !target.isDirectory) {
                        return errorToolResult("Directory not found: $rel")
                    }
                    val items = target.listFiles()?.sortedBy { it.name }?.map { f ->
                        buildJsonObject {
                            put("name", f.name)
                            put("is_dir", f.isDirectory)
                            put("size", if (f.isFile) f.length() else 0L)
                        }
                    }.orEmpty()
                    recordAudit(name, "ok", rel)
                    textToolResult(buildJsonObject { put("entries", buildJsonArray { items.forEach { add(it) } }) }.toString())
                }

                "fs_read" -> {
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull
                        ?: return errorToolResult("Missing path")
                    val target = resolveSandboxedFile(rel)
                    if (!target.exists() || !target.isFile) return errorToolResult("File not found: $rel")
                    if (target.length() > MAX_FS_READ_BYTES) return errorToolResult("File exceeds 1 MiB limit")
                    val text = withContext(Dispatchers.IO) { target.readText(StandardCharsets.UTF_8) }
                    recordAudit(name, "ok", rel)
                    textToolResult(text)
                }

                "fs_write" -> {
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull
                        ?: return errorToolResult("Missing path")
                    val content = args["content"]?.jsonPrimitive?.contentOrNull
                        ?: return errorToolResult("Missing content")
                    val bytes = content.toByteArray(StandardCharsets.UTF_8)
                    if (bytes.size > MAX_FS_WRITE_BYTES) {
                        return errorToolResult("Content exceeds 2 MiB write limit")
                    }
                    val target = resolveSandboxedFile(rel)
                    val decision = requestApproval(name, "写入文件: ${target.path} (${bytes.size} B)", "MEDIUM")
                    if (decision == ApprovalDecision.DENY) {
                        recordAudit(name, "denied", rel)
                        return errorToolResult("User denied fs_write")
                    }
                    withContext(Dispatchers.IO) {
                        target.parentFile?.mkdirs()
                        target.writeBytes(bytes)
                    }
                    recordAudit(name, "ok", "wrote ${bytes.size}B to $rel")
                    textToolResult("""{"ok":true,"bytes":${bytes.size}}""")
                }

                "fs_delete" -> {
                    val rel = args["path"]?.jsonPrimitive?.contentOrNull
                        ?: return errorToolResult("Missing path")
                    val target = resolveSandboxedFile(rel)
                    val root = sandboxRootProvider().canonicalFile
                    if (target.canonicalPath == root.path) {
                        recordAudit(name, "denied", "attempted sandbox root wipe")
                        return errorToolResult("Refusing to delete sandbox root directory")
                    }
                    val decision = requestApproval(name, "删除路径（仅允许单次审批）: ${target.path}", "HIGH")
                    if (decision == ApprovalDecision.DENY) {
                        recordAudit(name, "denied", rel)
                        return errorToolResult("User denied fs_delete")
                    }
                    val deleted = withContext(Dispatchers.IO) { target.deleteRecursively() }
                    recordAudit(name, if (deleted) "ok" else "failed", rel)
                    textToolResult("""{"ok":$deleted}""")
                }

                "hook_events_read" -> {
                    val pkgFilter = args["package"]?.jsonPrimitive?.contentOrNull
                    val kindFilter = args["kind"]?.jsonPrimitive?.contentOrNull
                    val limit = (args["limit"]?.jsonPrimitive?.intOrNull ?: 50).coerceIn(1, MAX_HOOK_EVENTS)
                    val filtered = _hookEvents.value.filter { ev ->
                        (pkgFilter.isNullOrBlank() || ev.pkg == pkgFilter) &&
                            (kindFilter.isNullOrBlank() || ev.kind == kindFilter)
                    }.take(limit)
                    val arr = buildJsonArray {
                        filtered.forEach { ev ->
                            add(buildJsonObject {
                                put("ts", ev.tsMs)
                                put("package", ev.pkg)
                                put("kind", ev.kind)
                                put("summary", ev.summary)
                                put("payload", ev.payloadJson)
                            })
                        }
                    }
                    recordAudit(name, "ok", "${filtered.size} events")
                    textToolResult(buildJsonObject { put("events", arr) }.toString())
                }

                "hook_events_clear" -> {
                    clearHookEvents()
                    recordAudit(name, "ok", "cleared")
                    textToolResult("""{"ok":true}""")
                }

                else -> errorToolResult("Unknown tool: $name")
            }
        } catch (t: Throwable) {
            recordAudit(name, "error", t.message ?: t.javaClass.simpleName)
            errorToolResult("${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private suspend fun requestApproval(toolName: String, summary: String, risk: String): ApprovalDecision {
        if (toolName !in NEVER_SESSION_APPROVE_TOOLS && sessionApprovedTools.contains(toolName)) {
            return ApprovalDecision.APPROVE_SESSION
        }
        val id = UUID.randomUUID().toString()
        val pending = PendingApproval(
            id = id,
            toolName = toolName,
            summary = summary,
            riskLevel = risk,
            createdAtMs = System.currentTimeMillis()
        )
        val deferred = CompletableDeferred<ApprovalDecision>()
        pendingDeferreds[id] = pending to deferred
        _pendingApprovals.value = pendingDeferreds.values.map { it.first }.sortedBy { it.createdAtMs }
        return try {
            withTimeoutOrNull(APPROVAL_TIMEOUT_MS) { deferred.await() } ?: ApprovalDecision.DENY
        } finally {
            pendingDeferreds.remove(id)
            _pendingApprovals.value = pendingDeferreds.values.map { it.first }.sortedBy { it.createdAtMs }
        }
    }

    private fun resolveSandboxedFile(requestedPath: String): File {
        val root = sandboxRootProvider().canonicalFile
        val candidate = if (requestedPath.startsWith("/")) {
            File(requestedPath).canonicalFile
        } else {
            File(root, requestedPath).canonicalFile
        }
        val rootPath = root.path
        val candPath = candidate.path
        if (candPath != rootPath && !candPath.startsWith("$rootPath${File.separator}")) {
            throw SecurityException("Path escapes sandbox root: $requestedPath")
        }
        return candidate
    }

    private suspend fun authorize(call: ApplicationCall): Boolean {
        if (!allowProxiedProvider() && hasForwardingHeaders(call)) {
            call.respond(HttpStatusCode.Forbidden, "Proxied requests disabled")
            return false
        }
        val supplied = extractBearer(call.request.header(HttpHeaders.Authorization))
        if (!isTokenValid(supplied)) {
            call.respond(HttpStatusCode.Unauthorized, "Invalid Bearer token")
            return false
        }
        return true
    }

    private fun hasForwardingHeaders(call: ApplicationCall): Boolean {
        return !call.request.header("X-Forwarded-For").isNullOrBlank() ||
            !call.request.header("Forwarded").isNullOrBlank() ||
            !call.request.header("CF-Connecting-IP").isNullOrBlank()
    }

    private fun isLoopback(call: ApplicationCall): Boolean {
        val remote = call.request.origin.remoteAddress
        return remote == "127.0.0.1" || remote == "::1" || remote == "0:0:0:0:0:0:0:1"
    }

    private fun extractBearer(headerValue: String?): String? {
        if (headerValue.isNullOrBlank()) return null
        if (!headerValue.startsWith("Bearer ", ignoreCase = true)) return null
        return headerValue.substring(7).trim()
    }

    private fun isTokenValid(supplied: String?): Boolean {
        val expected = bearerTokenProvider()
        if (expected.isBlank() || supplied.isNullOrBlank()) return false
        return MessageDigest.isEqual(
            expected.toByteArray(StandardCharsets.UTF_8),
            supplied.toByteArray(StandardCharsets.UTF_8)
        )
    }

    private fun recordAudit(tool: String, status: String, detail: String) {
        val entry = AuditEntry(
            id = UUID.randomUUID().toString(),
            tsMs = System.currentTimeMillis(),
            tool = tool,
            status = status,
            detail = detail
        )
        _auditLog.update { current -> (listOf(entry) + current).take(MAX_AUDIT_ENTRIES) }
    }

    private fun textToolResult(text: String): JsonObject = buildJsonObject {
        put("content", buildJsonArray {
            add(buildJsonObject {
                put("type", "text")
                put("text", text)
            })
        })
    }

    private fun errorToolResult(message: String): JsonObject = buildJsonObject {
        put("isError", true)
        put("content", buildJsonArray {
            add(buildJsonObject {
                put("type", "text")
                put("text", message)
            })
        })
    }

    private fun jsonRpcResult(id: JsonElement, result: JsonElement): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", result)
    }

    private fun jsonRpcError(id: JsonElement, code: Int, message: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("error", buildJsonObject {
            put("code", code)
            put("message", message)
        })
    }

    private fun toolSchemas() = buildJsonArray {
        fun addTool(name: String, description: String) {
            add(buildJsonObject {
                put("name", name)
                put("description", description)
                put("inputSchema", buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {})
                })
            })
        }
        addTool("display_create_or_get", "Create or retrieve the hidden Android virtual display")
        addTool("display_set_mode", "Update virtual display rotation, screen_off, or keep_awake mode")
        addTool("display_screenshot", "Capture a JPEG screenshot of the virtual display")
        addTool("display_ui_tree", "Dump the accessibility UI hierarchy of the virtual display")
        addTool("display_diagnostics", "Return vd-daemon UID, SDK, HyperOS flags, and frame metrics")
        addTool("input_tap", "Inject a touch tap at (x, y) on the virtual display")
        addTool("input_swipe", "Inject a swipe gesture from (start_x, start_y) to (end_x, end_y)")
        addTool("input_keys", "Send Android key events (BACK, HOME, APP_SWITCH, ENTER, etc.)")
        addTool("input_text", "Input text into the focused field on the virtual display")
        addTool("app_list", "List installed applications on the Android device")
        addTool("app_launch", "Launch an application directly onto the virtual display")
        addTool("app_pin", "Pin or unpin a package to stay attached to the virtual display")
        addTool("shell_exec", "Execute a shell command on device (requires per-call HITL user approval)")
        addTool("fs_list", "List files inside the authorized sandbox directory")
        addTool("fs_read", "Read a UTF-8 text file inside the authorized sandbox directory")
        addTool("fs_write", "Write a text file inside the sandbox (requires HITL user approval)")
        addTool("fs_delete", "Delete a file/folder inside the sandbox (requires per-call HITL user approval)")
        addTool("hook_events_read", "Read recent LSPosed hook events captured from target apps")
        addTool("hook_events_clear", "Clear the in-memory LSPosed hook event ring buffer")
    }

    companion object {
        const val MCP_PROTOCOL_VERSION = "2025-03-26"
        private const val APPROVAL_TIMEOUT_MS = 120_000L
        private const val MAX_FS_READ_BYTES = 1024 * 1024L
        private const val MAX_FS_WRITE_BYTES = 2 * 1024 * 1024
        private const val MAX_WS_FRAME_BYTES = 1 * 1024 * 1024L
        private const val MAX_AUDIT_ENTRIES = 200
        private const val MAX_HOOK_EVENTS = 500
        private val NEVER_SESSION_APPROVE_TOOLS = setOf("shell_exec", "fs_delete")
    }
}
