package com.meowvd.studio.net

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class VdDaemonException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class ScreenshotFrame(
    val width: Int,
    val height: Int,
    val rotation: Int,
    val format: String,
    val jpegBytes: ByteArray,
    val displayWidth: Int = width,
    val displayHeight: Int = height
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ScreenshotFrame) return false
        return width == other.width &&
            height == other.height &&
            rotation == other.rotation &&
            format == other.format &&
            displayWidth == other.displayWidth &&
            displayHeight == other.displayHeight &&
            jpegBytes.contentEquals(other.jpegBytes)
    }

    override fun hashCode(): Int {
        var h = width
        h = 31 * h + height
        h = 31 * h + rotation
        h = 31 * h + format.hashCode()
        h = 31 * h + displayWidth
        h = 31 * h + displayHeight
        h = 31 * h + jpegBytes.contentHashCode()
        return h
    }
}

/**
 * Binary TCP client matching daemon/src/com/meowvd/daemon/IpcServer.java verbatim:
 * Wire format: [4B big-endian length = 1 + payload.size][1B type: 0x01=JSON, 0x02=BIN, 0x03=ERR][payload].
 */
class VdDaemonClient(
    private val host: String = DEFAULT_HOST,
    private val port: Int = DEFAULT_PORT,
    private val connectTimeoutMs: Int = 3_000,
    private val readTimeoutMs: Int = 15_000,
    private val maxReconnectAttempts: Int = 3,
    private val baseBackoffMs: Long = 200L
) : Closeable {

    private val json = Json { ignoreUnknownKeys = true }
    private val ioMutex = Mutex()
    private val nextRequestId = AtomicInteger(1)

    @Volatile
    private var socket: Socket? = null
    private var dataIn: DataInputStream? = null
    private var dataOut: DataOutputStream? = null

    suspend fun createOrGetDisplay(
        width: Int = 720,
        height: Int = 1280,
        dpi: Int = 240,
        backend: String = "auto",
        recreate: Boolean = false
    ): JsonObject = rpc(
        method = "display.create_or_get",
        params = buildJsonObject {
            put("width", width)
            put("height", height)
            put("dpi", dpi)
            put("backend", backend)
            put("recreate", recreate)
        }
    )

    suspend fun setDisplayMode(
        rotation: Int? = null,
        screenOff: Boolean? = null,
        keepAwake: Boolean? = null,
        width: Int? = null,
        height: Int? = null,
        dpi: Int? = null,
        protectSensitive: Boolean? = null
    ): JsonObject = rpc(
        method = "display.set_mode",
        params = buildJsonObject {
            if (rotation != null) put("rotation", rotation)
            if (screenOff != null) put("screen_off", screenOff)
            if (keepAwake != null) put("keep_awake", keepAwake)
            if (width != null) put("width", width.coerceIn(240, 3840))
            if (height != null) put("height", height.coerceIn(240, 3840))
            if (dpi != null) put("dpi", dpi.coerceIn(120, 640))
            if (protectSensitive != null) put("protect_sensitive", protectSensitive)
        }
    )

    suspend fun sensitiveStatus(): JsonObject = rpc("display.sensitive_status")

    suspend fun captureScreenshot(
        format: String = "jpeg",
        quality: Int = 75,
        maxDimension: Int = 1280,
        allowSensitive: Boolean = false
    ): ScreenshotFrame = ioMutex.withLock {
        withContext(Dispatchers.IO) {
            val params = buildJsonObject {
                put("format", format)
                put("quality", quality.coerceIn(10, 100))
                put("max_dimension", maxDimension.coerceAtLeast(64))
                if (allowSensitive) put("allow_sensitive", true)
            }
            withReconnectLocked {
                writeFrame(requireOutLocked(), TYPE_JSON, encodeEnvelope("display.screenshot", params))

                val metaFrame = readFrame(requireInLocked())
                if (metaFrame.type == TYPE_ERR) {
                    throw VdDaemonException(decodeError(metaFrame.body))
                }
                if (metaFrame.type != TYPE_JSON) {
                    throw VdDaemonException("Expected JSON metadata frame, got 0x${hex(metaFrame.type)}")
                }
                val parsed = json.parseToJsonElement(metaFrame.body.toString(StandardCharsets.UTF_8)).jsonObject
                val meta = (parsed["result"] as? JsonObject) ?: parsed

                val binFrame = readFrame(requireInLocked())
                if (binFrame.type == TYPE_ERR) {
                    throw VdDaemonException(decodeError(binFrame.body))
                }
                if (binFrame.type != TYPE_BIN) {
                    throw VdDaemonException("Expected BIN image frame, got 0x${hex(binFrame.type)}")
                }

                val imgW = meta["width"]?.jsonPrimitive?.intOrNull ?: 0
                val imgH = meta["height"]?.jsonPrimitive?.intOrNull ?: 0
                ScreenshotFrame(
                    width = imgW,
                    height = imgH,
                    rotation = meta["rotation"]?.jsonPrimitive?.intOrNull ?: 0,
                    format = meta["format"]?.jsonPrimitive?.contentOrNull ?: format,
                    jpegBytes = binFrame.body,
                    displayWidth = meta["display_width"]?.jsonPrimitive?.intOrNull ?: imgW,
                    displayHeight = meta["display_height"]?.jsonPrimitive?.intOrNull ?: imgH
                )
            }
        }
    }

    suspend fun uiTree(maxDepth: Int = 12, includeInvisible: Boolean = false): JsonObject = rpc(
        method = "display.ui_tree",
        params = buildJsonObject {
            put("max_depth", maxDepth)
            put("include_invisible", includeInvisible)
        }
    )

    suspend fun diagnostics(): JsonObject = rpc("display.diagnostics")

    suspend fun tap(
        x: Float,
        y: Float,
        durationMs: Int = 50,
        count: Int = 1,
        allowSensitive: Boolean = false
    ): JsonObject = rpc(
        method = "input.tap",
        params = buildJsonObject {
            put("x", x.toDouble())
            put("y", y.toDouble())
            put("duration_ms", durationMs)
            put("count", count.coerceIn(1, 5))
            if (allowSensitive) put("allow_sensitive", true)
        }
    )

    suspend fun swipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Int = 300,
        steps: Int = 15,
        allowSensitive: Boolean = false
    ): JsonObject = rpc(
        method = "input.swipe",
        params = buildJsonObject {
            put("start_x", startX.toDouble())
            put("start_y", startY.toDouble())
            put("end_x", endX.toDouble())
            put("end_y", endY.toDouble())
            put("duration_ms", durationMs)
            put("steps", steps)
            if (allowSensitive) put("allow_sensitive", true)
        }
    )

    suspend fun sendKeys(keys: List<String>, intervalMs: Int = 40): JsonObject = rpc(
        method = "input.keys",
        params = buildJsonObject {
            put("keys", buildJsonArray { keys.forEach { add(JsonPrimitive(it)) } })
            put("interval_ms", intervalMs)
        }
    )

    suspend fun typeText(
        text: String,
        submit: Boolean = false,
        clearFirst: Boolean = false,
        allowSensitive: Boolean = false
    ): JsonObject = rpc(
        method = "input.text",
        params = buildJsonObject {
            put("text", text)
            put("submit", submit)
            put("clear_first", clearFirst)
            if (allowSensitive) put("allow_sensitive", true)
        }
    )

    suspend fun listApps(
        query: String = "",
        includeSystem: Boolean = false,
        limit: Int = 100
    ): JsonObject = rpc(
        method = "app.list",
        params = buildJsonObject {
            put("query", query)
            put("include_system", includeSystem)
            put("limit", limit)
        }
    )

    suspend fun launchApp(
        packageName: String,
        activity: String? = null,
        forceStopFirst: Boolean = false,
        excludeFromRecents: Boolean = true
    ): JsonObject = rpc(
        method = "app.launch",
        params = buildJsonObject {
            put("package_name", packageName)
            if (!activity.isNullOrBlank()) put("activity", activity)
            put("force_stop_first", forceStopFirst)
            put("exclude_from_recents", excludeFromRecents)
        }
    )

    suspend fun pinApp(packageName: String, pinned: Boolean = true): JsonObject = rpc(
        method = "app.pin",
        params = buildJsonObject {
            put("package_name", packageName)
            put("pinned", pinned)
        }
    )

    suspend fun isAlive(): Boolean = ioMutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                openIfNeededLocked()
                executeJsonOnceLocked("display.diagnostics", buildJsonObject {})
                true
            } catch (_: Exception) {
                closeQuietlyLocked()
                false
            }
        }
    }

    suspend fun rpc(method: String, params: JsonObject = buildJsonObject {}): JsonObject =
        ioMutex.withLock {
            withContext(Dispatchers.IO) {
                withReconnectLocked {
                    executeJsonOnceLocked(method, params)
                }
            }
        }

    private fun executeJsonOnceLocked(method: String, params: JsonObject): JsonObject {
        writeFrame(requireOutLocked(), TYPE_JSON, encodeEnvelope(method, params))
        val frame = readFrame(requireInLocked())
        return when (frame.type) {
            TYPE_ERR -> throw VdDaemonException(decodeError(frame.body))
            TYPE_JSON -> {
                val root = json.parseToJsonElement(frame.body.toString(StandardCharsets.UTF_8)).jsonObject
                val errEl = root["error"]
                if (errEl != null && errEl.toString() != "null") {
                    throw VdDaemonException(errEl.toString())
                }
                when (val result = root["result"]) {
                    is JsonObject -> result
                    is JsonArray -> buildJsonObject { put("items", result) }
                    null -> root
                    else -> buildJsonObject { put("value", result) }
                }
            }
            else -> throw VdDaemonException("Unexpected frame type 0x${hex(frame.type)} for $method")
        }
    }

    private suspend fun <T> withReconnectLocked(block: () -> T): T {
        var lastFailure: IOException? = null
        val tries = maxReconnectAttempts.coerceAtLeast(1)
        for (i in 0 until tries) {
            try {
                openIfNeededLocked()
                return block()
            } catch (e: VdDaemonException) {
                throw e
            } catch (e: IOException) {
                lastFailure = e
                closeQuietlyLocked()
                if (i + 1 < tries) delay(baseBackoffMs shl i)
            }
        }
        throw VdDaemonException("vd-daemon unreachable on $host:$port after $tries attempts", lastFailure)
    }

    private fun openIfNeededLocked() {
        val current = socket
        if (current != null && !current.isClosed && current.isConnected) return
        closeQuietlyLocked()
        val s = Socket()
        s.tcpNoDelay = true
        s.soTimeout = readTimeoutMs
        s.connect(InetSocketAddress(host, port), connectTimeoutMs)
        socket = s
        dataIn = DataInputStream(BufferedInputStream(s.getInputStream()))
        dataOut = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
    }

    private fun requireInLocked(): DataInputStream =
        dataIn ?: throw IOException("Daemon input stream closed")

    private fun requireOutLocked(): DataOutputStream =
        dataOut ?: throw IOException("Daemon output stream closed")

    private fun encodeEnvelope(method: String, params: JsonObject): ByteArray {
        val env = buildJsonObject {
            put("id", nextRequestId.getAndIncrement())
            put("method", method)
            put("params", params)
        }
        return json.encodeToString(JsonObject.serializer(), env).toByteArray(StandardCharsets.UTF_8)
    }

    private fun decodeError(body: ByteArray): String {
        val raw = body.toString(StandardCharsets.UTF_8)
        return runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            obj["error"]?.jsonPrimitive?.contentOrNull
                ?: obj["message"]?.jsonPrimitive?.contentOrNull
                ?: raw
        }.getOrDefault(raw)
    }

    private fun hex(b: Byte): String = b.toInt().and(0xFF).toString(16).padStart(2, '0')

    private fun closeQuietlyLocked() {
        runCatching { dataIn?.close() }
        runCatching { dataOut?.close() }
        runCatching { socket?.close() }
        dataIn = null
        dataOut = null
        socket = null
    }

    override fun close() = closeQuietlyLocked()

    internal data class WireFrame(val type: Byte, val body: ByteArray)

    companion object {
        const val DEFAULT_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 18765
        const val TYPE_JSON: Byte = 0x01
        const val TYPE_BIN: Byte = 0x02
        const val TYPE_ERR: Byte = 0x03
        const val MAX_FRAME_LEN: Int = 16 * 1024 * 1024

        internal fun writeFrame(out: DataOutputStream, type: Byte, payload: ByteArray) {
            val frameLen = 1 + payload.size
            if (frameLen !in 1..MAX_FRAME_LEN) {
                throw VdDaemonException("Invalid outbound frame length: $frameLen")
            }
            out.writeInt(frameLen)
            out.writeByte(type.toInt())
            if (payload.isNotEmpty()) out.write(payload)
            out.flush()
        }

        internal fun readFrame(inp: DataInputStream): WireFrame {
            val len = try {
                inp.readInt()
            } catch (e: EOFException) {
                throw IOException("Daemon closed stream before frame length", e)
            }
            if (len !in 1..MAX_FRAME_LEN) {
                throw VdDaemonException("Invalid inbound frame length: $len")
            }
            val type = inp.readByte()
            val body = ByteArray(len - 1)
            if (body.isNotEmpty()) inp.readFully(body)
            return WireFrame(type, body)
        }
    }
}
