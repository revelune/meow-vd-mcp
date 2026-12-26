package com.meowvd.studio.net

import android.content.Context
import com.meowvd.studio.model.ApprovalDecision
import com.meowvd.studio.model.AuditEntry
import com.meowvd.studio.model.HookEvent
import com.meowvd.studio.model.PendingApproval
import com.meowvd.studio.overlay.AnnotationItem
import com.meowvd.studio.overlay.AnnotationManager
import com.meowvd.studio.overlay.AnnotationOverlayService
import com.meowvd.studio.overlay.AnnotationType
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
    private val shellExecutor: suspend (String) -> Pair<Int, String>,
    private val overlayContext: Context? = null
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

    private val actionEpoch = AtomicInteger(0)
    private val lastFrameHash = AtomicReference<String?>(null)

    @Volatile
    private var lastDisplayWidth: Int = 720

    @Volatile
    private var lastDisplayHeight: Int = 1280

    @Volatile
    private var hasDisplayDimensions: Boolean = false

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
                            val groupFilter = parseToolGroups(call)
                            val result = buildJsonObject { put("tools", toolSchemas(groupFilter)) }
                            call.respondText(
                                jsonRpcResult(id, result).toString(),
                                ContentType.Application.Json,
                                HttpStatusCode.OK
                            )
                        }

                        "tools/call" -> {
                            val toolName = params["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            val arguments = params["arguments"] as? JsonObject ?: buildJsonObject {}
                            val groupFilter = parseToolGroups(call)
                            val toolResp = if (groupFilter != null && !isToolAllowed(toolName, groupFilter)) {
                                errorToolResult("Tool '$toolName' is disabled by tool group filter")
                            } else {
                                executeTool(toolName, arguments)
                            }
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
            "cancel" -> {
                actionEpoch.incrementAndGet()
                recordAudit("display_cancel", "ok", "aborted via websocket")
            }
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
                    val reqW = args["width"]?.jsonPrimitive?.intOrNull ?: 720
                    val reqH = args["height"]?.jsonPrimitive?.intOrNull ?: 1280
                    val res = daemon.createOrGetDisplay(
                        width = reqW.coerceIn(240, 3840),
                        height = reqH.coerceIn(240, 3840),
                        dpi = (args["dpi"]?.jsonPrimitive?.intOrNull ?: 240).coerceIn(120, 640),
                        backend = args["backend"]?.jsonPrimitive?.contentOrNull ?: "auto",
                        recreate = args["recreate"]?.jsonPrimitive?.booleanOrNull ?: false
                    )
                    val w = res["width"]?.jsonPrimitive?.intOrNull ?: reqW
                    val h = res["height"]?.jsonPrimitive?.intOrNull ?: reqH
                    updateCachedDisplaySize(w, h)
                    recordAudit(name, "ok", "display ready ${w}x${h}")
                    textToolResult(res.toString())
                }

                "display_set_mode" -> {
                    val res = daemon.setDisplayMode(
                        rotation = args["rotation"]?.jsonPrimitive?.intOrNull,
                        screenOff = args["screen_off"]?.jsonPrimitive?.booleanOrNull,
                        keepAwake = args["keep_awake"]?.jsonPrimitive?.booleanOrNull,
                        width = args["width"]?.jsonPrimitive?.intOrNull,
                        height = args["height"]?.jsonPrimitive?.intOrNull,
                        dpi = args["dpi"]?.jsonPrimitive?.intOrNull,
                        protectSensitive = args["protect_sensitive"]?.jsonPrimitive?.booleanOrNull
                    )
                    val w = res["width"]?.jsonPrimitive?.intOrNull
                    val h = res["height"]?.jsonPrimitive?.intOrNull
                    if (w != null && h != null && w > 0 && h > 0) {
                        updateCachedDisplaySize(w, h)
                    }
                    recordAudit(name, "ok", res.toString())
                    textToolResult(res.toString())
                }

                "display_sensitive_status" -> {
                    val res = daemon.sensitiveStatus()
                    recordAudit(name, "ok", "sensitive=${res["sensitive"]?.jsonPrimitive?.booleanOrNull}")
                    textToolResult(res.toString())
                }

                "display_annotate" -> {
                    val action = args["action"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: "add"
                    if (action == "clear") {
                        val id = args["id"]?.jsonPrimitive?.contentOrNull
                        val removed = AnnotationManager.clear(id)
                        val remaining = AnnotationManager.activeAnnotations().size
                        val ctx = overlayContext
                        if (remaining == 0 && ctx != null) {
                            runCatching { AnnotationOverlayService.hide(ctx) }
                        }
                        recordAudit(name, "ok", "clear removed=$removed active=$remaining")
                        textToolResult(
                            buildJsonObject {
                                put("ok", true)
                                put("removed", removed)
                                put("active", remaining)
                            }.toString()
                        )
                    } else {
                        val rawItems = args["items"]?.jsonArray
                        val toAdd = mutableListOf<AnnotationItem>()
                        if (rawItems != null) {
                            for (el in rawItems) {
                                val obj = el as? JsonObject ?: continue
                                parseAnnotationItem(obj)?.let { toAdd.add(it) }
                            }
                        } else {
                            parseAnnotationItem(args)?.let { toAdd.add(it) }
                        }
                        if (toAdd.isEmpty()) {
                            return errorToolResult("No valid annotation item provided (expected type: circle|rect|arrow|text plus x,y)")
                        }
                        AnnotationManager.addBatch(toAdd)
                        val ctx = overlayContext
                        val hasPerm = ctx?.let { runCatching { AnnotationOverlayService.canDrawOverlays(it) }.getOrDefault(false) } ?: false
                        val shown = if (ctx != null) {
                            runCatching { AnnotationOverlayService.show(ctx) }.getOrDefault(false)
                        } else {
                            false
                        }
                        val activeCount = AnnotationManager.activeAnnotations().size
                        recordAudit(name, "ok", "added=${toAdd.size} active=$activeCount shown=$shown")
                        textToolResult(
                            buildJsonObject {
                                put("ok", true)
                                put("added", toAdd.size)
                                put("active", activeCount)
                                put("overlay_shown", shown)
                                put("overlay_permission", hasPerm)
                            }.toString()
                        )
                    }
                }

                "display_screenshot" -> {
                    val shot = captureTrackedScreenshot(
                        format = args["format"]?.jsonPrimitive?.contentOrNull ?: "jpeg",
                        quality = args["quality"]?.jsonPrimitive?.intOrNull ?: targetQualityProvider(),
                        maxDimension = args["max_dimension"]?.jsonPrimitive?.intOrNull ?: 1280,
                        allowSensitive = args["allow_sensitive"]?.jsonPrimitive?.booleanOrNull ?: false
                    )
                    recordAudit(name, "ok", "${shot.frame.width}x${shot.frame.height} (${shot.frame.jpegBytes.size}B, changed=${shot.changed})")
                    buildJsonObject {
                        put("content", buildJsonArray {
                            add(imageBlock(shot.frame))
                            add(textBlock(screenshotMetaJson(shot).toString()))
                        })
                    }
                }

                "display_ui_tree" -> {
                    val res = daemon.uiTree(
                        maxDepth = (args["max_depth"]?.jsonPrimitive?.intOrNull ?: 12).coerceIn(1, 32),
                        includeInvisible = args["include_invisible"]?.jsonPrimitive?.booleanOrNull ?: false
                    )
                    recordAudit(name, "ok", "ui_tree dumped")
                    textToolResult(res.toString())
                }

                "display_diagnostics" -> {
                    val res = daemon.diagnostics()
                    val dw = res["width"]?.jsonPrimitive?.intOrNull
                    val dh = res["height"]?.jsonPrimitive?.intOrNull
                    if (dw != null && dh != null && dw > 0 && dh > 0) {
                        updateCachedDisplaySize(dw, dh)
                    }
                    recordAudit(name, "ok", "diagnostics")
                    textToolResult(res.toString())
                }

                "display_cancel" -> {
                    val nextEpoch = actionEpoch.incrementAndGet()
                    recordAudit(name, "ok", "aborted epoch=$nextEpoch")
                    textToolResult(
                        buildJsonObject {
                            put("ok", true)
                            put("aborted", true)
                            put("epoch", nextEpoch)
                        }.toString()
                    )
                }

                "display_batch_actions" -> {
                    val actions = args["actions"]?.jsonArray
                        ?: return errorToolResult("Missing actions array")
                    if (actions.isEmpty()) {
                        return errorToolResult("actions array must not be empty")
                    }
                    if (actions.size > MAX_BATCH_ACTIONS) {
                        return errorToolResult("actions exceeds max limit of $MAX_BATCH_ACTIONS")
                    }
                    val startEpoch = actionEpoch.get()
                    val stepResults = mutableListOf<JsonObject>()
                    var aborted = false
                    var failed = false
                    for ((idx, el) in actions.withIndex()) {
                        if (actionEpoch.get() != startEpoch) {
                            aborted = true
                            break
                        }
                        val step = el as? JsonObject ?: run {
                            stepResults.add(buildJsonObject {
                                put("index", idx)
                                put("ok", false)
                                put("error", "Step must be a JSON object")
                            })
                            failed = true
                            break
                        }
                        val stepType = step["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val stepOutcome = executeBatchStep(stepType, step)
                        stepResults.add(buildJsonObject {
                            put("index", idx)
                            put("type", stepType)
                            put("ok", stepOutcome.first)
                            put("detail", stepOutcome.second)
                        })
                        if (!stepOutcome.first) {
                            failed = true
                            break
                        }
                    }
                    val summary = buildJsonObject {
                        put("ok", !failed && !aborted)
                        put("aborted", aborted)
                        put("completed", stepResults.count { it["ok"]?.jsonPrimitive?.booleanOrNull == true })
                        put("total", actions.size)
                        put("steps", buildJsonArray { stepResults.forEach { add(it) } })
                    }
                    recordAudit(
                        name,
                        when {
                            aborted -> "aborted"
                            failed -> "partial"
                            else -> "ok"
                        },
                        "${stepResults.size}/${actions.size} steps"
                    )
                    buildActionResponse(summary, args, defaultWaitMs = 150L, isError = failed)
                }

                "input_tap" -> {
                    val rawX = args["x"]?.jsonPrimitive?.doubleOrNull
                        ?: return errorToolResult("Missing x")
                    val rawY = args["y"]?.jsonPrimitive?.doubleOrNull
                        ?: return errorToolResult("Missing y")
                    val normalized = args["normalized"]?.jsonPrimitive?.booleanOrNull ?: false
                    val (x, y) = resolveCoords(rawX, rawY, normalized)
                    val res = daemon.tap(
                        x = x,
                        y = y,
                        durationMs = (args["duration_ms"]?.jsonPrimitive?.intOrNull ?: 50).coerceIn(10, 5000),
                        count = (args["count"]?.jsonPrimitive?.intOrNull ?: 1).coerceIn(1, 5),
                        allowSensitive = args["allow_sensitive"]?.jsonPrimitive?.booleanOrNull ?: false
                    )
                    recordAudit(name, "ok", "tap(${x.toInt()},${y.toInt()})")
                    buildActionResponse(res, args)
                }

                "input_swipe" -> {
                    val rawSx = args["start_x"]?.jsonPrimitive?.doubleOrNull
                        ?: return errorToolResult("Missing start_x")
                    val rawSy = args["start_y"]?.jsonPrimitive?.doubleOrNull
                        ?: return errorToolResult("Missing start_y")
                    val rawEx = args["end_x"]?.jsonPrimitive?.doubleOrNull
                        ?: return errorToolResult("Missing end_x")
                    val rawEy = args["end_y"]?.jsonPrimitive?.doubleOrNull
                        ?: return errorToolResult("Missing end_y")
                    val normalized = args["normalized"]?.jsonPrimitive?.booleanOrNull ?: false
                    val (sx, sy) = resolveCoords(rawSx, rawSy, normalized)
                    val (ex, ey) = resolveCoords(rawEx, rawEy, normalized)
                    val res = daemon.swipe(
                        startX = sx,
                        startY = sy,
                        endX = ex,
                        endY = ey,
                        durationMs = (args["duration_ms"]?.jsonPrimitive?.intOrNull ?: 300).coerceIn(50, 5000),
                        steps = (args["steps"]?.jsonPrimitive?.intOrNull ?: 15).coerceIn(2, 100),
                        allowSensitive = args["allow_sensitive"]?.jsonPrimitive?.booleanOrNull ?: false
                    )
                    recordAudit(name, "ok", "swipe(${sx.toInt()},${sy.toInt()}->${ex.toInt()},${ey.toInt()})")
                    buildActionResponse(res, args)
                }

                "input_keys" -> {
                    val keys = args["keys"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
                        ?: return errorToolResult("Missing keys array")
                    if (keys.isEmpty()) return errorToolResult("keys array must not be empty")
                    val res = daemon.sendKeys(keys, (args["interval_ms"]?.jsonPrimitive?.intOrNull ?: 40).coerceIn(0, 1000))
                    recordAudit(name, "ok", "keys=${keys.joinToString(",")}")
                    buildActionResponse(res, args)
                }

                "input_text" -> {
                    val text = args["text"]?.jsonPrimitive?.contentOrNull
                        ?: return errorToolResult("Missing text")
                    val res = daemon.typeText(
                        text = text,
                        submit = args["submit"]?.jsonPrimitive?.booleanOrNull ?: false,
                        clearFirst = args["clear_first"]?.jsonPrimitive?.booleanOrNull ?: false,
                        allowSensitive = args["allow_sensitive"]?.jsonPrimitive?.booleanOrNull ?: false
                    )
                    recordAudit(name, "ok", "text(${text.length} chars)")
                    buildActionResponse(res, args)
                }

                "app_list" -> {
                    val res = daemon.listApps(
                        query = args["query"]?.jsonPrimitive?.contentOrNull ?: "",
                        includeSystem = args["include_system"]?.jsonPrimitive?.booleanOrNull ?: false,
                        limit = (args["limit"]?.jsonPrimitive?.intOrNull ?: 100).coerceIn(1, 500)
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
                    buildActionResponse(res, args, defaultWaitMs = 450L)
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
            val rawMsg = t.message ?: t.javaClass.simpleName
            if (SensitiveScreenGuard.isSensitiveBlockedMessage(rawMsg)) {
                val guided = SensitiveScreenGuard.formatBlockedGuidance(rawMsg)
                recordAudit(name, "blocked_sensitive", rawMsg.take(120))
                errorToolResult(guided)
            } else {
                recordAudit(name, "error", rawMsg)
                errorToolResult("${t.javaClass.simpleName}: $rawMsg")
            }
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

    private data class TrackedScreenshot(
        val frame: ScreenshotFrame,
        val changed: Boolean,
        val sha256Prefix: String
    )

    private fun updateCachedDisplaySize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            lastDisplayWidth = width
            lastDisplayHeight = height
            hasDisplayDimensions = true
        }
    }

    private suspend fun resolveCoords(rawX: Double, rawY: Double, normalized: Boolean): Pair<Float, Float> {
        if (!normalized) {
            return rawX.toFloat() to rawY.toFloat()
        }
        if (rawX !in 0.0..1.0 || rawY !in 0.0..1.0) {
            throw IllegalArgumentException("Normalized coordinates must be within 0.0..1.0 (got x=$rawX, y=$rawY)")
        }
        if (!hasDisplayDimensions) {
            runCatching {
                val diag = daemon.diagnostics()
                val dw = diag["width"]?.jsonPrimitive?.intOrNull
                val dh = diag["height"]?.jsonPrimitive?.intOrNull
                if (dw != null && dh != null) updateCachedDisplaySize(dw, dh)
            }
        }
        return (rawX * lastDisplayWidth).toFloat() to (rawY * lastDisplayHeight).toFloat()
    }

    private suspend fun captureTrackedScreenshot(
        format: String = "jpeg",
        quality: Int = targetQualityProvider(),
        maxDimension: Int = 1280,
        allowSensitive: Boolean = false
    ): TrackedScreenshot {
        val shot = daemon.captureScreenshot(
            format = format,
            quality = quality.coerceIn(10, 100),
            maxDimension = maxDimension.coerceIn(240, 2560),
            allowSensitive = allowSensitive
        )
        if (shot.displayWidth > 0 && shot.displayHeight > 0) {
            updateCachedDisplaySize(shot.displayWidth, shot.displayHeight)
        } else if (!hasDisplayDimensions && shot.width > 0 && shot.height > 0) {
            updateCachedDisplaySize(shot.width, shot.height)
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(shot.jpegBytes)
        val hexPrefix = digest.take(8).joinToString("") { "%02x".format(it) }
        val prev = lastFrameHash.getAndSet(hexPrefix)
        val changed = prev == null || prev != hexPrefix
        return TrackedScreenshot(frame = shot, changed = changed, sha256Prefix = hexPrefix)
    }

    private suspend fun executeBatchStep(stepType: String, step: JsonObject): Pair<Boolean, String> {
        return try {
            when (stepType) {
                "tap" -> {
                    val rawX = step["x"]?.jsonPrimitive?.doubleOrNull
                        ?: return false to "Missing x"
                    val rawY = step["y"]?.jsonPrimitive?.doubleOrNull
                        ?: return false to "Missing y"
                    val normalized = step["normalized"]?.jsonPrimitive?.booleanOrNull ?: false
                    val (x, y) = resolveCoords(rawX, rawY, normalized)
                    daemon.tap(
                        x = x,
                        y = y,
                        durationMs = (step["duration_ms"]?.jsonPrimitive?.intOrNull ?: 50).coerceIn(10, 5000),
                        count = (step["count"]?.jsonPrimitive?.intOrNull ?: 1).coerceIn(1, 5),
                        allowSensitive = step["allow_sensitive"]?.jsonPrimitive?.booleanOrNull ?: false
                    )
                    true to "tap(${x.toInt()},${y.toInt()})"
                }

                "swipe" -> {
                    val rawSx = step["start_x"]?.jsonPrimitive?.doubleOrNull
                        ?: return false to "Missing start_x"
                    val rawSy = step["start_y"]?.jsonPrimitive?.doubleOrNull
                        ?: return false to "Missing start_y"
                    val rawEx = step["end_x"]?.jsonPrimitive?.doubleOrNull
                        ?: return false to "Missing end_x"
                    val rawEy = step["end_y"]?.jsonPrimitive?.doubleOrNull
                        ?: return false to "Missing end_y"
                    val normalized = step["normalized"]?.jsonPrimitive?.booleanOrNull ?: false
                    val (sx, sy) = resolveCoords(rawSx, rawSy, normalized)
                    val (ex, ey) = resolveCoords(rawEx, rawEy, normalized)
                    daemon.swipe(
                        startX = sx,
                        startY = sy,
                        endX = ex,
                        endY = ey,
                        durationMs = (step["duration_ms"]?.jsonPrimitive?.intOrNull ?: 300).coerceIn(50, 5000),
                        steps = (step["steps"]?.jsonPrimitive?.intOrNull ?: 15).coerceIn(2, 100),
                        allowSensitive = step["allow_sensitive"]?.jsonPrimitive?.booleanOrNull ?: false
                    )
                    true to "swipe(${sx.toInt()},${sy.toInt()}->${ex.toInt()},${ey.toInt()})"
                }

                "keys" -> {
                    val keys = step["keys"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
                        ?: return false to "Missing keys"
                    if (keys.isEmpty()) return false to "Empty keys"
                    daemon.sendKeys(keys, (step["interval_ms"]?.jsonPrimitive?.intOrNull ?: 40).coerceIn(0, 1000))
                    true to "keys=${keys.joinToString(",")}"
                }

                "text" -> {
                    val text = step["text"]?.jsonPrimitive?.contentOrNull
                        ?: return false to "Missing text"
                    daemon.typeText(
                        text = text,
                        submit = step["submit"]?.jsonPrimitive?.booleanOrNull ?: false,
                        clearFirst = step["clear_first"]?.jsonPrimitive?.booleanOrNull ?: false,
                        allowSensitive = step["allow_sensitive"]?.jsonPrimitive?.booleanOrNull ?: false
                    )
                    true to "text(${text.length} chars)"
                }

                "wait" -> {
                    val ms = (step["ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 250L).coerceIn(0L, MAX_WAIT_MS)
                    delay(ms)
                    true to "wait(${ms}ms)"
                }

                "launch_app" -> {
                    val pkg = step["package_name"]?.jsonPrimitive?.contentOrNull
                        ?: return false to "Missing package_name"
                    daemon.launchApp(
                        packageName = pkg,
                        activity = step["activity"]?.jsonPrimitive?.contentOrNull,
                        forceStopFirst = step["force_stop_first"]?.jsonPrimitive?.booleanOrNull ?: false,
                        excludeFromRecents = step["exclude_from_recents"]?.jsonPrimitive?.booleanOrNull ?: true
                    )
                    true to "launch($pkg)"
                }

                else -> false to "Unsupported batch action type: $stepType"
            }
        } catch (t: Throwable) {
            false to (t.message ?: t.javaClass.simpleName)
        }
    }

    private suspend fun buildActionResponse(
        result: JsonObject,
        args: JsonObject,
        defaultWaitMs: Long = 150L,
        isError: Boolean = false
    ): JsonObject {
        val returnScreen = args["return_screen"]?.jsonPrimitive?.booleanOrNull ?: false
        val returnUiTree = args["return_ui_tree"]?.jsonPrimitive?.booleanOrNull ?: false
        val waitUntilChanged = args["wait_until_changed"]?.jsonPrimitive?.booleanOrNull ?: false
        val timeoutMs = (args["timeout_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: DEFAULT_CHANGE_TIMEOUT_MS)
            .coerceIn(300L, MAX_WAIT_MS)
        val explicitWaitMs = args["wait_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()?.coerceIn(0L, MAX_WAIT_MS)

        if (!returnScreen && !returnUiTree) {
            if (explicitWaitMs != null && explicitWaitMs > 0L) delay(explicitWaitMs)
            return if (isError) errorToolResult(result.toString()) else textToolResult(result.toString())
        }

        val blocks = mutableListOf<JsonObject>()
        blocks.add(textBlock(result.toString()))

        val fmt = args["format"]?.jsonPrimitive?.contentOrNull ?: "jpeg"
        val quality = args["quality"]?.jsonPrimitive?.intOrNull ?: FAST_SCREEN_QUALITY
        val maxDim = args["max_dimension"]?.jsonPrimitive?.intOrNull ?: FAST_SCREEN_MAX_DIM
        val allowSens = args["allow_sensitive"]?.jsonPrimitive?.booleanOrNull ?: false

        var preCapturedShot: TrackedScreenshot? = null
        var waitedMs = 0L

        if (returnScreen && waitUntilChanged) {
            val tStart = System.currentTimeMillis()
            val prevHash = lastFrameHash.get()
            if (explicitWaitMs != null && explicitWaitMs > 0L) delay(explicitWaitMs)
            while (true) {
                val attempt = runCatching {
                    captureTrackedScreenshot(
                        format = fmt,
                        quality = quality,
                        maxDimension = maxDim,
                        allowSensitive = allowSens
                    )
                }
                if (attempt.isFailure) {
                    val err = attempt.exceptionOrNull()!!
                    val rawErr = err.message ?: err.javaClass.simpleName
                    val errText = if (SensitiveScreenGuard.isSensitiveBlockedMessage(rawErr)) {
                        SensitiveScreenGuard.formatBlockedGuidance(rawErr)
                    } else {
                        rawErr
                    }
                    blocks.add(textBlock(buildJsonObject { put("screen_error", errText) }.toString()))
                    break
                }
                val shot = attempt.getOrThrow()
                val elapsed = System.currentTimeMillis() - tStart
                if (prevHash == null || shot.sha256Prefix != prevHash || elapsed >= timeoutMs) {
                    if (prevHash != null && shot.sha256Prefix != prevHash && elapsed < timeoutMs) {
                        // Brief settle so transition frames finish rendering
                        delay(CHANGE_SETTLE_MS)
                        preCapturedShot = runCatching {
                            captureTrackedScreenshot(format = fmt, quality = quality, maxDimension = maxDim, allowSensitive = allowSens)
                        }.getOrDefault(shot)
                    } else {
                        preCapturedShot = shot
                    }
                    waitedMs = System.currentTimeMillis() - tStart
                    break
                }
                delay(CHANGE_POLL_MS)
            }
        } else {
            val delayMs = explicitWaitMs ?: defaultWaitMs
            if (delayMs > 0L) delay(delayMs)
            waitedMs = delayMs
        }

        if (returnScreen) {
            val shotResult = if (preCapturedShot != null) {
                Result.success(preCapturedShot)
            } else {
                runCatching {
                    captureTrackedScreenshot(
                        format = fmt,
                        quality = quality,
                        maxDimension = maxDim,
                        allowSensitive = allowSens
                    )
                }
            }
            shotResult.onSuccess { shot ->
                blocks.add(imageBlock(shot.frame))
                blocks.add(textBlock(screenshotMetaJson(shot, waitedMs).toString()))
            }.onFailure { err ->
                if (!waitUntilChanged) {
                    val rawErr = err.message ?: err.javaClass.simpleName
                    val errText = if (SensitiveScreenGuard.isSensitiveBlockedMessage(rawErr)) {
                        SensitiveScreenGuard.formatBlockedGuidance(rawErr)
                    } else {
                        rawErr
                    }
                    blocks.add(textBlock(buildJsonObject { put("screen_error", errText) }.toString()))
                }
            }
        }

        if (returnUiTree) {
            runCatching {
                val tree = daemon.uiTree(
                    maxDepth = (args["max_depth"]?.jsonPrimitive?.intOrNull ?: 10).coerceIn(1, 32),
                    includeInvisible = false
                )
                blocks.add(textBlock(buildJsonObject { put("ui_tree", tree) }.toString()))
            }.onFailure { err ->
                blocks.add(textBlock("""{"ui_tree_error":"${err.message ?: err.javaClass.simpleName}"}"""))
            }
        }

        return buildJsonObject {
            if (isError) put("isError", true)
            put("content", buildJsonArray { blocks.forEach { add(it) } })
        }
    }

    private fun screenshotMetaJson(shot: TrackedScreenshot, waitedMs: Long? = null): JsonObject = buildJsonObject {
        put("width", shot.frame.width)
        put("height", shot.frame.height)
        put("rotation", shot.frame.rotation)
        put("bytes", shot.frame.jpegBytes.size)
        put("changed", shot.changed)
        put("sha256_prefix", shot.sha256Prefix)
        put("display_width", lastDisplayWidth)
        put("display_height", lastDisplayHeight)
        if (waitedMs != null) put("waited_ms", waitedMs)
    }

    private fun imageBlock(frame: ScreenshotFrame): JsonObject = buildJsonObject {
        put("type", "image")
        put("data", Base64.getEncoder().encodeToString(frame.jpegBytes))
        put("mimeType", "image/${frame.format}")
    }

    private fun textBlock(text: String): JsonObject = buildJsonObject {
        put("type", "text")
        put("text", text)
    }

    private fun parseAnnotationItem(obj: JsonObject): AnnotationItem? {
        val typeRaw = obj["shape"]?.jsonPrimitive?.contentOrNull
            ?: obj["type"]?.jsonPrimitive?.contentOrNull
            ?: return null
        val type = AnnotationType.fromWire(typeRaw) ?: return null
        val x = obj["x"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: return null
        val y = obj["y"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: return null
        val x2 = obj["x2"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: x
        val y2 = obj["y2"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: y
        val radius = obj["radius"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: AnnotationManager.DEFAULT_RADIUS
        val text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val color = obj["color"]?.jsonPrimitive?.contentOrNull ?: AnnotationManager.DEFAULT_COLOR_HEX
        val strokeWidth = obj["stroke_width"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: AnnotationManager.DEFAULT_STROKE_WIDTH_PX
        val normalized = obj["normalized"]?.jsonPrimitive?.booleanOrNull ?: true
        val ttlMs = (obj["ttl_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: AnnotationManager.DEFAULT_TTL_MS)
            .coerceIn(AnnotationManager.MIN_TTL_MS, AnnotationManager.MAX_TTL_MS)
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        return AnnotationItem(
            id = id,
            type = type,
            x = x,
            y = y,
            x2 = x2,
            y2 = y2,
            radius = radius,
            text = text.take(AnnotationManager.MAX_TEXT_LENGTH),
            colorHex = AnnotationManager.normalizeColorHex(color),
            strokeWidthPx = strokeWidth.coerceIn(AnnotationManager.MIN_STROKE_WIDTH_PX, AnnotationManager.MAX_STROKE_WIDTH_PX),
            normalized = normalized,
            ttlMs = ttlMs,
            createdAtMs = now,
            expiresAtMs = now + ttlMs
        )
    }

    private fun parseToolGroups(call: ApplicationCall): Set<String>? {
        val raw = call.request.header("X-Meow-Tool-Groups")
            ?: call.request.queryParameters["groups"]
            ?: return null
        val groups = raw.split(",")
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        return groups.ifEmpty { null }
    }

    private fun isToolAllowed(name: String, groups: Set<String>): Boolean {
        val g = TOOL_GROUPS[name] ?: return false
        return g in groups
    }

    private fun textToolResult(text: String): JsonObject = buildJsonObject {
        put("content", buildJsonArray {
            add(textBlock(text))
        })
    }

    private fun errorToolResult(message: String): JsonObject = buildJsonObject {
        put("isError", true)
        put("content", buildJsonArray {
            add(textBlock(message))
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

    private fun toolSchemas(groupFilter: Set<String>? = null) = buildJsonArray {
        fun prop(type: String, desc: String, extra: (kotlinx.serialization.json.JsonObjectBuilder.() -> Unit)? = null): JsonObject =
            buildJsonObject {
                put("type", type)
                put("description", desc)
                extra?.invoke(this)
            }

        fun addClosedLoopProps(target: kotlinx.serialization.json.JsonObjectBuilder) {
            with(target) {
                put("wait_ms", prop("integer", "Optional settle delay in ms (0-5000) before capturing screen/UI tree"))
                put("wait_until_changed", prop("boolean", "If true with return_screen, poll every 120ms and return immediately once the frame hash changes (plus 150ms settle)"))
                put("timeout_ms", prop("integer", "Max wait in ms for wait_until_changed (300-5000, default 2500)"))
                put("return_screen", prop("boolean", "If true, capture and return a compact screenshot after the action in the same call"))
                put("return_ui_tree", prop("boolean", "If true, capture and return the UI hierarchy after the action in the same call"))
                put("format", prop("string", "Optional image format (jpeg, webp, png; default jpeg)"))
                put("quality", prop("integer", "Optional screenshot quality (10-100, default 60 for fast closed-loop)"))
                put("max_dimension", prop("integer", "Optional screenshot max side (240-2560, default 720 for fast closed-loop)"))
            }
        }

        fun addTool(
            name: String,
            description: String,
            properties: JsonObject,
            required: List<String> = emptyList(),
            readOnly: Boolean = false,
            destructive: Boolean = false,
            idempotent: Boolean = false,
            openWorld: Boolean = false
        ) {
            if (groupFilter != null && !isToolAllowed(name, groupFilter)) return
            add(buildJsonObject {
                put("name", name)
                put("description", description)
                put("inputSchema", buildJsonObject {
                    put("type", "object")
                    put("properties", properties)
                    if (required.isNotEmpty()) {
                        put("required", buildJsonArray {
                            required.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                        })
                    }
                    put("additionalProperties", false)
                })
                put("annotations", buildJsonObject {
                    put("readOnlyHint", readOnly)
                    put("destructiveHint", destructive)
                    put("idempotentHint", idempotent)
                    put("openWorldHint", openWorld)
                })
            })
        }

        addTool(
            "display_create_or_get",
            "Create or retrieve the hidden Android virtual display for isolated agent control.",
            buildJsonObject {
                put("width", prop("integer", "Virtual display width in pixels (240-3840, default 720)"))
                put("height", prop("integer", "Virtual display height in pixels (240-3840, default 1280)"))
                put("dpi", prop("integer", "Virtual display density DPI (120-640, default 240)"))
                put("backend", prop("string", "Display backend: auto, legacy, or vdm (default auto)"))
                put("recreate", prop("boolean", "Force recreate the virtual display if it already exists"))
            },
            idempotent = true
        )

        addTool(
            "display_set_mode",
            "Live-update virtual display resolution, dpi, rotation (auto-swaps portrait/landscape in place), screen_off, keep_awake, or protect_sensitive.",
            buildJsonObject {
                put("width", prop("integer", "New logical width in pixels (240-3840), resized in place"))
                put("height", prop("integer", "New logical height in pixels (240-3840), resized in place"))
                put("dpi", prop("integer", "New density DPI (120-640)"))
                put("rotation", prop("integer", "Display rotation: 0, 90, 180, or 270 (swaps W/H on orientation change)"))
                put("screen_off", prop("boolean", "Turn off physical panel while keeping VD alive"))
                put("keep_awake", prop("boolean", "Keep virtual display awake"))
                put("protect_sensitive", prop("boolean", "Enable/disable password, payment & banking screen guard (default true)"))
            }
        )

        addTool(
            "display_sensitive_status",
            "Inspect whether the virtual display currently shows a sensitive screen (password field, payment, banking, lockscreen).",
            buildJsonObject {},
            readOnly = true
        )

        addTool(
            "display_annotate",
            "Draw or clear click-through Skydive-style overlay annotations (circle, rect, arrow, text bubble) with auto-fade TTL.",
            buildJsonObject {
                put("action", prop("string", "add or clear (default add)"))
                put("id", prop("string", "Optional annotation ID (upsert on add; single clear on clear)"))
                put("shape", prop("string", "circle, rect, arrow, or text"))
                put("type", prop("string", "Alias for shape"))
                put("x", prop("number", "Center/start X coordinate"))
                put("y", prop("number", "Center/start Y coordinate"))
                put("x2", prop("number", "End X coordinate for rect/arrow"))
                put("y2", prop("number", "End Y coordinate for rect/arrow"))
                put("radius", prop("number", "Circle radius (default 0.06 normalized)"))
                put("text", prop("string", "Callout text label (max 240 chars)"))
                put("color", prop("string", "Hex color #RRGGBB or #AARRGGBB (default #FF4D6D)"))
                put("stroke_width", prop("number", "Stroke width in px (1-64, default 6)"))
                put("normalized", prop("boolean", "Treat coordinates as 0.0-1.0 fractions (default true)"))
                put("ttl_ms", prop("integer", "Auto-fade lifetime in ms (300-30000, default 4000)"))
                put("items", prop("array", "Optional batch array of annotation objects for atomic add"))
            }
        )

        addTool(
            "display_screenshot",
            "Capture a screenshot of the virtual display. Returns an image block plus coordinate and frame-change metadata (changed, sha256_prefix).",
            buildJsonObject {
                put("format", prop("string", "Image format: jpeg, png, or webp (default jpeg)"))
                put("quality", prop("integer", "Compression quality 10-100"))
                put("max_dimension", prop("integer", "Maximum image dimension in pixels (240-2560, default 1280)"))
            },
            readOnly = true
        )

        addTool(
            "display_ui_tree",
            "Dump the accessibility UI hierarchy of the virtual display.",
            buildJsonObject {
                put("max_depth", prop("integer", "Maximum tree depth (1-32, default 12)"))
                put("include_invisible", prop("boolean", "Include invisible nodes (default false)"))
            },
            readOnly = true
        )

        addTool(
            "display_diagnostics",
            "Return vd-daemon UID, SDK version, dimensions, HyperOS flags, and frame metrics.",
            buildJsonObject {},
            readOnly = true
        )

        addTool(
            "display_cancel",
            "Immediately abort any in-flight display_batch_actions sequence (Skydive-style emergency stop).",
            buildJsonObject {},
            idempotent = true
        )

        addTool(
            "display_batch_actions",
            "Execute a sequence of 1-20 virtual display actions in a single round trip (tap, swipe, keys, text, wait, launch_app). Stops on first failure or display_cancel.",
            buildJsonObject {
                put("actions", prop("array", "Ordered list of action objects. Each requires 'type': tap|swipe|keys|text|wait|launch_app plus its parameters.") {
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("type", prop("string", "Action type: tap, swipe, keys, text, wait, or launch_app"))
                            put("x", prop("number", "Tap X (pixels, or 0.0-1.0 when normalized=true)"))
                            put("y", prop("number", "Tap Y (pixels, or 0.0-1.0 when normalized=true)"))
                            put("start_x", prop("number", "Swipe start X"))
                            put("start_y", prop("number", "Swipe start Y"))
                            put("end_x", prop("number", "Swipe end X"))
                            put("end_y", prop("number", "Swipe end Y"))
                            put("normalized", prop("boolean", "If true, treat coordinates as 0.0-1.0 fractions of display width/height"))
                            put("duration_ms", prop("integer", "Tap hold or swipe duration in ms"))
                            put("steps", prop("integer", "Swipe interpolation steps (2-100)"))
                            put("count", prop("integer", "Tap repeat count (1-5)"))
                            put("keys", prop("array", "Key names for type=keys (BACK, HOME, APP_SWITCH, ENTER, etc.)"))
                            put("interval_ms", prop("integer", "Delay between key events in ms"))
                            put("text", prop("string", "Text for type=text"))
                            put("submit", prop("boolean", "Press ENTER after typing"))
                            put("clear_first", prop("boolean", "Clear focused field before typing"))
                            put("ms", prop("integer", "Sleep duration in ms for type=wait (0-5000)"))
                            put("package_name", prop("string", "Package name for type=launch_app"))
                            put("activity", prop("string", "Optional activity name for type=launch_app"))
                        })
                        put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("type")) })
                    })
                })
                addClosedLoopProps(this)
            },
            required = listOf("actions")
        )

        addTool(
            "input_tap",
            "Inject a touch tap on the virtual display. Supports pixel or normalized (0.0-1.0) coordinates and optional return_screen/return_ui_tree closed loop.",
            buildJsonObject {
                put("x", prop("number", "Target X coordinate"))
                put("y", prop("number", "Target Y coordinate"))
                put("normalized", prop("boolean", "If true, x/y are 0.0-1.0 fractions of display width/height"))
                put("duration_ms", prop("integer", "Touch hold duration in ms (10-5000, default 50)"))
                put("count", prop("integer", "Tap count (1-5, default 1)"))
                addClosedLoopProps(this)
            },
            required = listOf("x", "y")
        )

        addTool(
            "input_swipe",
            "Inject a swipe gesture on the virtual display. Supports pixel or normalized (0.0-1.0) coordinates and optional return_screen/return_ui_tree closed loop.",
            buildJsonObject {
                put("start_x", prop("number", "Start X coordinate"))
                put("start_y", prop("number", "Start Y coordinate"))
                put("end_x", prop("number", "End X coordinate"))
                put("end_y", prop("number", "End Y coordinate"))
                put("normalized", prop("boolean", "If true, coordinates are 0.0-1.0 fractions of display width/height"))
                put("duration_ms", prop("integer", "Swipe duration in ms (50-5000, default 300)"))
                put("steps", prop("integer", "Number of interpolation steps (2-100, default 15)"))
                addClosedLoopProps(this)
            },
            required = listOf("start_x", "start_y", "end_x", "end_y")
        )

        addTool(
            "input_keys",
            "Send Android key events (BACK, HOME, APP_SWITCH, ENTER, etc.) to the virtual display.",
            buildJsonObject {
                put("keys", prop("array", "Ordered list of Android key names or keycodes"))
                put("interval_ms", prop("integer", "Delay between keys in ms (0-1000, default 40)"))
                addClosedLoopProps(this)
            },
            required = listOf("keys")
        )

        addTool(
            "input_text",
            "Input text into the focused field on the virtual display.",
            buildJsonObject {
                put("text", prop("string", "UTF-8 text to type"))
                put("submit", prop("boolean", "Press ENTER after typing (default false)"))
                put("clear_first", prop("boolean", "Clear focused field before typing (default false)"))
                addClosedLoopProps(this)
            },
            required = listOf("text")
        )

        addTool(
            "app_list",
            "List installed applications on the Android device.",
            buildJsonObject {
                put("query", prop("string", "Optional filter query matching package or label"))
                put("include_system", prop("boolean", "Include system apps (default false)"))
                put("limit", prop("integer", "Max results (1-500, default 100)"))
            },
            readOnly = true
        )

        addTool(
            "app_launch",
            "Launch an application directly onto the virtual display.",
            buildJsonObject {
                put("package_name", prop("string", "Android package name"))
                put("activity", prop("string", "Optional activity class name"))
                put("force_stop_first", prop("boolean", "Force-stop app before launching (default false)"))
                put("exclude_from_recents", prop("boolean", "Exclude launched task from recents (default true)"))
                addClosedLoopProps(this)
            },
            required = listOf("package_name")
        )

        addTool(
            "app_pin",
            "Pin or unpin a package to stay attached to the virtual display.",
            buildJsonObject {
                put("package_name", prop("string", "Android package name"))
                put("pinned", prop("boolean", "True to pin, false to unpin (default true)"))
            },
            required = listOf("package_name"),
            idempotent = true
        )

        addTool(
            "shell_exec",
            "Execute a shell command on device (requires per-call HITL user approval).",
            buildJsonObject {
                put("command", prop("string", "Shell command to execute"))
            },
            required = listOf("command"),
            destructive = true,
            openWorld = true
        )

        addTool(
            "fs_list",
            "List files inside the authorized sandbox directory.",
            buildJsonObject {
                put("path", prop("string", "Relative directory path inside sandbox (default '.')"))
            },
            readOnly = true
        )

        addTool(
            "fs_read",
            "Read a UTF-8 text file inside the authorized sandbox directory (max 1 MiB).",
            buildJsonObject {
                put("path", prop("string", "File path inside sandbox"))
            },
            required = listOf("path"),
            readOnly = true
        )

        addTool(
            "fs_write",
            "Write a UTF-8 text file inside the sandbox (max 2 MiB, requires HITL user approval).",
            buildJsonObject {
                put("path", prop("string", "Target file path inside sandbox"))
                put("content", prop("string", "UTF-8 file contents"))
            },
            required = listOf("path", "content"),
            destructive = true
        )

        addTool(
            "fs_delete",
            "Delete a file or directory inside the sandbox (requires per-call HITL user approval).",
            buildJsonObject {
                put("path", prop("string", "Target path inside sandbox"))
            },
            required = listOf("path"),
            destructive = true
        )

        addTool(
            "hook_events_read",
            "Read recent LSPosed hook events captured from target apps.",
            buildJsonObject {
                put("package", prop("string", "Optional package filter"))
                put("kind", prop("string", "Optional event kind filter"))
                put("limit", prop("integer", "Maximum events to return (1-500, default 50)"))
            },
            readOnly = true
        )

        addTool(
            "hook_events_clear",
            "Clear the in-memory LSPosed hook event ring buffer.",
            buildJsonObject {},
            destructive = true,
            idempotent = true
        )
    }

    companion object {
        const val MCP_PROTOCOL_VERSION = "2025-03-26"
        private const val APPROVAL_TIMEOUT_MS = 120_000L
        private const val MAX_WAIT_MS = 5_000L
        private const val DEFAULT_CHANGE_TIMEOUT_MS = 2_500L
        private const val CHANGE_POLL_MS = 120L
        private const val CHANGE_SETTLE_MS = 150L
        private const val FAST_SCREEN_QUALITY = 60
        private const val FAST_SCREEN_MAX_DIM = 720
        private const val MAX_BATCH_ACTIONS = 20
        private const val MAX_FS_READ_BYTES = 1024 * 1024L
        private const val MAX_FS_WRITE_BYTES = 2 * 1024 * 1024
        private const val MAX_WS_FRAME_BYTES = 1 * 1024 * 1024L
        private const val MAX_AUDIT_ENTRIES = 200
        private const val MAX_HOOK_EVENTS = 500
        private val NEVER_SESSION_APPROVE_TOOLS = setOf("shell_exec", "fs_delete")
        private val TOOL_GROUPS = mapOf(
            "display_create_or_get" to "display",
            "display_set_mode" to "display",
            "display_screenshot" to "display",
            "display_ui_tree" to "display",
            "display_diagnostics" to "display",
            "display_cancel" to "display",
            "display_batch_actions" to "display",
            "display_sensitive_status" to "display",
            "display_annotate" to "display",
            "input_tap" to "input",
            "input_swipe" to "input",
            "input_keys" to "input",
            "input_text" to "input",
            "app_list" to "app",
            "app_launch" to "app",
            "app_pin" to "app",
            "shell_exec" to "shell",
            "fs_list" to "fs",
            "fs_read" to "fs",
            "fs_write" to "fs",
            "fs_delete" to "fs",
            "hook_events_read" to "hook",
            "hook_events_clear" to "hook"
        )
    }
}
