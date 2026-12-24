package com.meowvd.studio.tunnel

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit

sealed class TokenValidationResult {
    data class Valid(
        val cleanToken: String,
        val shortTunnelId: String,
        val accountShort: String
    ) : TokenValidationResult()

    data class Invalid(val reason: String) : TokenValidationResult()
}

enum class CheckStage {
    IDLE,
    CHECKING,
    PASSED,
    FAILED
}

data class TunnelSelfCheck(
    val localPort: CheckStage = CheckStage.IDLE,
    val tunnelReady: CheckStage = CheckStage.IDLE,
    val publicDomain: CheckStage = CheckStage.IDLE,
    val detail: String = ""
)

data class TunnelState(
    val running: Boolean = false,
    val statusText: String = "未启动",
    val lastError: String = "",
    val selfCheck: TunnelSelfCheck = TunnelSelfCheck()
)

object CfTokenValidator {
    private val json = Json { ignoreUnknownKeys = true }

    fun sanitizeDomain(raw: String): String = raw.trim()
        .removePrefix("https://")
        .removePrefix("http://")
        .substringBefore("/")
        .trim()
        .lowercase()

    fun stripCliPrefix(raw: String): String {
        var s = raw.trim()
        val marker = "--token"
        val idx = s.indexOf(marker)
        if (idx >= 0) {
            s = s.substring(idx + marker.length).trim()
            if (s.startsWith("=")) s = s.substring(1).trim()
        }
        return s.trim('"', '\'', '`', ' ', '\n', '\r', '\t')
            .substringBefore(" ")
            .trim('"', '\'', '`')
    }

    fun validate(raw: String): TokenValidationResult {
        val clean = stripCliPrefix(raw)
        if (clean.isEmpty()) return TokenValidationResult.Invalid("Token 不能为空")

        val decodedBytes = decodeBase64Flexible(clean)
            ?: return TokenValidationResult.Invalid("不是有效的 Base64 Cloudflare Tunnel Token")

        val text = decodedBytes.toString(StandardCharsets.UTF_8)
        val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: return TokenValidationResult.Invalid("Token 解码后不是合法 JSON")

        val accountTag = obj["a"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val tunnelId = obj["t"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val secret = obj["s"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

        if (accountTag.isEmpty() || tunnelId.isEmpty() || secret.isEmpty()) {
            return TokenValidationResult.Invalid("Token 缺少必要字段 (a / t / s)")
        }

        return TokenValidationResult.Valid(
            cleanToken = clean,
            shortTunnelId = tunnelId.take(8) + "…",
            accountShort = accountTag.take(6) + "…"
        )
    }

    private fun decodeBase64Flexible(input: String): ByteArray? {
        val normalized = input.replace('-', '+').replace('_', '/')
        val padLen = (4 - normalized.length % 4) % 4
        val padded = normalized + "=".repeat(padLen)
        return runCatching { Base64.getDecoder().decode(padded) }.getOrNull()
    }
}

object McpClientConfigGenerator {
    private val prettyJson = Json { prettyPrint = true }

    fun buildCursorConfig(endpointUrl: String, bearerToken: String): String {
        val obj = buildJsonObject {
            put("mcpServers", buildJsonObject {
                put("meow-vd", buildJsonObject {
                    put("url", endpointUrl)
                    put("headers", buildJsonObject {
                        put("Authorization", "Bearer $bearerToken")
                    })
                })
            })
        }
        return prettyJson.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), obj)
    }

    fun buildOpenCodeConfig(endpointUrl: String, bearerToken: String): String {
        val obj = buildJsonObject {
            put("mcp", buildJsonObject {
                put("meow-vd", buildJsonObject {
                    put("type", "remote")
                    put("url", endpointUrl)
                    put("headers", buildJsonObject {
                        put("Authorization", "Bearer $bearerToken")
                    })
                })
            })
        }
        return prettyJson.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), obj)
    }

    fun buildGeminiCliConfig(endpointUrl: String, bearerToken: String): String {
        val obj = buildJsonObject {
            put("mcpServers", buildJsonObject {
                put("meow-vd", buildJsonObject {
                    put("httpUrl", endpointUrl)
                    put("headers", buildJsonObject {
                        put("Authorization", "Bearer $bearerToken")
                    })
                })
            })
        }
        return prettyJson.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), obj)
    }

    fun buildClaudeDesktopConfig(endpointUrl: String, bearerToken: String): String {
        val obj = buildJsonObject {
            put("mcpServers", buildJsonObject {
                put("meow-vd", buildJsonObject {
                    put("command", "npx")
                    put("args", buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive("-y"))
                        add(kotlinx.serialization.json.JsonPrimitive("mcp-remote"))
                        add(kotlinx.serialization.json.JsonPrimitive(endpointUrl))
                        add(kotlinx.serialization.json.JsonPrimitive("--header"))
                        add(kotlinx.serialization.json.JsonPrimitive("Authorization:Bearer $bearerToken"))
                    })
                })
            })
        }
        return prettyJson.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), obj)
    }
}

class CloudflaredManager(context: Context) {

    private val appContext: Context = context.applicationContext
    private val processMutex = Mutex()
    private val _state = MutableStateFlow(TunnelState())
    val state: StateFlow<TunnelState> = _state.asStateFlow()

    @Volatile
    private var process: Process? = null

    suspend fun start(token: String, protocol: String): Boolean = processMutex.withLock {
        withContext(Dispatchers.IO) {
            val validation = CfTokenValidator.validate(token)
            if (validation !is TokenValidationResult.Valid) {
                val msg = (validation as TokenValidationResult.Invalid).reason
                _state.update { it.copy(running = false, statusText = "令牌无效", lastError = msg) }
                return@withContext false
            }

            val bin = File(appContext.applicationInfo.nativeLibraryDir, "libcloudflared.so")
            if (!bin.exists()) {
                _state.update {
                    it.copy(
                        running = false,
                        statusText = "缺少内核",
                        lastError = "未在 nativeLibraryDir 找到 libcloudflared.so"
                    )
                }
                return@withContext false
            }

            stopLocked()

            val edges = resolveArgotunnelIpv4Edges()
            val safeProto = if (protocol == "quic") "quic" else "http2"
            val args = mutableListOf(
                bin.absolutePath,
                "tunnel",
                "--no-autoupdate",
                "--protocol", safeProto,
                "--edge-ip-version", "4",
                "--grace-period", "5s",
                "--metrics", "127.0.0.1:$METRICS_PORT"
            )
            for (ip in edges.take(4)) {
                args.add("--edge")
                args.add("$ip:7844")
            }
            args.add("run")

            val cacheHome = File(appContext.cacheDir, "cf_home").apply { mkdirs() }
            return@withContext try {
                // Redirect output to /dev/null so cloudflared never deadlocks on a full 64KB OS pipe buffer
                val pb = ProcessBuilder(args)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.to(File("/dev/null")))
                val env = pb.environment()
                env["TUNNEL_TOKEN"] = validation.cleanToken
                env["SSL_CERT_DIR"] = "/system/etc/security/cacerts"
                env["NO_PROXY"] = "127.0.0.1,localhost,::1"
                env["HOME"] = cacheHome.absolutePath
                env["TMPDIR"] = cacheHome.absolutePath
                val p = pb.start()
                process = p
                _state.update {
                    it.copy(
                        running = true,
                        statusText = "已启动 (${validation.shortTunnelId})",
                        lastError = ""
                    )
                }
                true
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        running = false,
                        statusText = "启动失败",
                        lastError = t.message ?: t.javaClass.simpleName
                    )
                }
                false
            }
        }
    }

    suspend fun stop() = processMutex.withLock {
        withContext(Dispatchers.IO) { stopLocked() }
    }

    fun stopSync() {
        stopLocked()
    }

    private fun stopLocked() {
        process?.let { p ->
            runCatching {
                p.destroy()
                if (!p.waitFor(2, TimeUnit.SECONDS)) {
                    p.destroyForcibly()
                    p.waitFor(2, TimeUnit.SECONDS)
                }
            }
        }
        process = null
        _state.update { it.copy(running = false, statusText = "未启动") }
    }

    suspend fun runSelfCheck(mcpPort: Int, boundDomain: String): TunnelSelfCheck = withContext(Dispatchers.IO) {
        _state.update {
            it.copy(
                selfCheck = TunnelSelfCheck(
                    localPort = CheckStage.CHECKING,
                    tunnelReady = CheckStage.CHECKING,
                    publicDomain = CheckStage.CHECKING,
                    detail = "正在执行三段连通性自检…"
                )
            )
        }

        val stage1 = httpProbe("http://127.0.0.1:$mcpPort/healthz")
        val localOk = stage1 == 200

        val stage2 = httpProbe("http://127.0.0.1:$METRICS_PORT/ready")
        val readyOk = stage2 == 200

        val cleanDomain = CfTokenValidator.sanitizeDomain(boundDomain)
        val stage3: Int
        val publicStage: CheckStage
        val hint: String

        if (cleanDomain.isBlank()) {
            stage3 = -1
            publicStage = CheckStage.IDLE
            hint = if (localOk && readyOk) "本地与隧道就绪（未填写绑定域名）" else "请先开启 MCP 服务与隧道"
        } else {
            stage3 = httpProbe("https://$cleanDomain/healthz")
            publicStage = if (stage3 == 200) CheckStage.PASSED else CheckStage.FAILED
            hint = when {
                stage3 == 200 -> "三段自检全部通过，可远程连接 MCP"
                stage3 == 404 || stage3 == 530 -> "HTTP $stage3：请在 Cloudflare Zero Trust 控制台添加 Public Hostname 指向 127.0.0.1:$mcpPort"
                stage3 == 502 -> "HTTP 502：本地端口与控制台配置不一致，或 MCP 服务未启动"
                !localOk -> "本地 MCP 服务 (:$mcpPort) 未响应"
                !readyOk -> "cloudflared 尚未与边缘节点建立连接"
                else -> "公网探测失败 (code=$stage3)，请检查域名解析与网络"
            }
        }

        val result = TunnelSelfCheck(
            localPort = if (localOk) CheckStage.PASSED else CheckStage.FAILED,
            tunnelReady = if (readyOk) CheckStage.PASSED else CheckStage.FAILED,
            publicDomain = publicStage,
            detail = hint
        )
        _state.update { it.copy(selfCheck = result) }
        result
    }

    private fun resolveArgotunnelIpv4Edges(): List<String> {
        val hosts = listOf("region1.v2.argotunnel.com", "region2.v2.argotunnel.com")
        val ips = LinkedHashSet<String>()
        for (h in hosts) {
            runCatching {
                InetAddress.getAllByName(h)
                    .filterIsInstance<Inet4Address>()
                    .mapNotNull { it.hostAddress }
                    .forEach { ips.add(it) }
            }
        }
        return ips.toList()
    }

    private fun httpProbe(urlStr: String): Int = try {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 4_000
            conn.readTimeout = 4_000
            conn.instanceFollowRedirects = true
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    } catch (_: Throwable) {
        -1
    }

    companion object {
        const val METRICS_PORT = 49312
    }
}
