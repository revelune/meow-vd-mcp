package com.meowvd.studio.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class McpServerEngineTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun mcpSchemasFilteringNormalizedClosedLoopBatchAndCancel() {
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())
        val recordedRequests = CopyOnWriteArrayList<String>()
        val running = AtomicBoolean(true)
        val daemonServer = ServerSocket(0)
        val daemonThread = thread(start = true, isDaemon = true) {
            daemonServer.use { ss ->
                try {
                    ss.accept().use { sock ->
                        val inp = DataInputStream(sock.getInputStream())
                        val out = DataOutputStream(sock.getOutputStream())
                        while (running.get()) {
                            val len = runCatching { inp.readInt() }.getOrElse { break }
                            val type = inp.readByte()
                            val body = ByteArray(len - 1)
                            inp.readFully(body)
                            val reqStr = body.toString(StandardCharsets.UTF_8)
                            recordedRequests.add(reqStr)
                            val reqObj = json.parseToJsonElement(reqStr).jsonObject
                            val method = reqObj["method"]?.jsonPrimitive?.content.orEmpty()
                            val id = reqObj["id"]?.jsonPrimitive?.int ?: 1

                            when (method) {
                                "display.diagnostics" -> {
                                    writeJson(out, """{"id":$id,"result":{"uid":2000,"sdk_int":36,"width":720,"height":1280}}""")
                                }
                                "display.screenshot" -> {
                                    writeJson(out, """{"width":360,"height":640,"display_width":720,"display_height":1280,"rotation":0,"format":"jpeg"}""")
                                    out.writeInt(1 + fakeJpeg.size)
                                    out.writeByte(VdDaemonClient.TYPE_BIN.toInt())
                                    out.write(fakeJpeg)
                                    out.flush()
                                }
                                "display.set_mode" -> {
                                    val w = reqObj["params"]?.jsonObject?.get("width")?.jsonPrimitive?.int ?: 1280
                                    val h = reqObj["params"]?.jsonObject?.get("height")?.jsonPrimitive?.int ?: 720
                                    val dpi = reqObj["params"]?.jsonObject?.get("dpi")?.jsonPrimitive?.int ?: 240
                                    val rot = reqObj["params"]?.jsonObject?.get("rotation")?.jsonPrimitive?.int ?: 90
                                    writeJson(out, """{"id":$id,"result":{"ok":true,"resized":true,"width":$w,"height":$h,"dpi":$dpi,"rotation":$rot}}""")
                                }
                                "display.sensitive_status" -> {
                                    writeJson(out, """{"id":$id,"result":{"sensitive":false,"reason":"ok","package_name":"com.android.settings","activity":"Settings","has_password_field":false}}""")
                                }
                                "input.tap", "input.swipe", "input.keys", "input.text" -> {
                                    writeJson(out, """{"id":$id,"result":{"ok":true,"method":"$method"}}""")
                                }
                                else -> {
                                    writeJson(out, """{"id":$id,"result":{"ok":true}}""")
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        val mcpPort = ServerSocket(0).use { it.localPort }
        val token = "test-bearer-token-12345"
        val sandboxDir = File(System.getProperty("java.io.tmpdir"), "meow_vd_mcp_test_${System.nanoTime()}").apply {
            mkdirs()
        }
        val daemonClient = VdDaemonClient(host = "127.0.0.1", port = daemonServer.localPort)
        val engine = McpServerEngine(
            daemon = daemonClient,
            sandboxRootProvider = { sandboxDir },
            bearerTokenProvider = { token },
            allowProxiedProvider = { false },
            targetFpsProvider = { 10 },
            targetQualityProvider = { 75 },
            shellExecutor = { cmd -> 0 to "ok:$cmd" }
        )

        try {
            engine.start(port = mcpPort, host = "127.0.0.1")
            Thread.sleep(300)

            // 1. Initialize
            val initResp = postMcp(
                port = mcpPort,
                token = token,
                payload = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}"""
            )
            assertEquals("2025-03-26", initResp["result"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content)

            // 2. Full tools/list has non-empty inputSchema properties & annotations
            val listResp = postMcp(
                port = mcpPort,
                token = token,
                payload = """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}"""
            )
            val tools = listResp["result"]!!.jsonObject["tools"]!!.jsonArray
            assertEquals(23, tools.size)
            val tapTool = tools.first { it.jsonObject["name"]!!.jsonPrimitive.content == "input_tap" }.jsonObject
            val tapProps = tapTool["inputSchema"]!!.jsonObject["properties"]!!.jsonObject
            assertTrue(tapProps.containsKey("x"))
            assertTrue(tapProps.containsKey("y"))
            assertTrue(tapProps.containsKey("normalized"))
            assertTrue(tapProps.containsKey("return_screen"))
            assertNotNull(tapTool["annotations"]?.jsonObject)

            // 3. Tool group filtering limits exposed tools and blocks disallowed calls
            val filteredResp = postMcp(
                port = mcpPort,
                token = token,
                payload = """{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}""",
                headers = mapOf("X-Meow-Tool-Groups" to "display,input")
            )
            val filteredNames = filteredResp["result"]!!.jsonObject["tools"]!!.jsonArray
                .map { it.jsonObject["name"]!!.jsonPrimitive.content }
                .toSet()
            assertTrue(filteredNames.contains("display_batch_actions"))
            assertTrue(filteredNames.contains("input_tap"))
            assertFalse(filteredNames.contains("shell_exec"))
            assertFalse(filteredNames.contains("fs_read"))

            val blockedCall = postMcp(
                port = mcpPort,
                token = token,
                payload = """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"shell_exec","arguments":{"command":"echo hi"}}}""",
                headers = mapOf("X-Meow-Tool-Groups" to "display,input")
            )
            assertTrue(blockedCall["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)

            // 4. Normalized tap + closed-loop return_screen (first frame => changed=true)
            val tapResp = postMcp(
                port = mcpPort,
                token = token,
                payload = """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"input_tap","arguments":{"x":0.5,"y":0.5,"normalized":true,"return_screen":true,"wait_ms":0}}}"""
            )
            val tapContent = tapResp["result"]!!.jsonObject["content"]!!.jsonArray
            assertEquals(3, tapContent.size)
            assertEquals("image", tapContent[1].jsonObject["type"]!!.jsonPrimitive.content)
            val meta1 = json.parseToJsonElement(tapContent[2].jsonObject["text"]!!.jsonPrimitive.content).jsonObject
            assertTrue(meta1["changed"]!!.jsonPrimitive.boolean)
            val tapWire = recordedRequests.first { it.contains("\"input.tap\"") }
            val tapParams = json.parseToJsonElement(tapWire).jsonObject["params"]!!.jsonObject
            assertEquals(360.0, tapParams["x"]!!.jsonPrimitive.double, 0.5)
            assertEquals(640.0, tapParams["y"]!!.jsonPrimitive.double, 0.5)

            // 5. Batch actions + closed-loop return_screen (identical frame => changed=false)
            val batchResp = postMcp(
                port = mcpPort,
                token = token,
                payload = """{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"display_batch_actions","arguments":{"actions":[{"type":"tap","x":0.25,"y":0.25,"normalized":true},{"type":"wait","ms":0},{"type":"text","text":"hello"}],"return_screen":true,"wait_ms":0}}}"""
            )
            val batchContent = batchResp["result"]!!.jsonObject["content"]!!.jsonArray
            val batchSummary = json.parseToJsonElement(batchContent[0].jsonObject["text"]!!.jsonPrimitive.content).jsonObject
            assertTrue(batchSummary["ok"]!!.jsonPrimitive.boolean)
            assertEquals(3, batchSummary["completed"]!!.jsonPrimitive.int)
            val meta2 = json.parseToJsonElement(batchContent[2].jsonObject["text"]!!.jsonPrimitive.content).jsonObject
            assertFalse(meta2["changed"]!!.jsonPrimitive.boolean)

            // 6. Emergency stop display_cancel
            val cancelResp = postMcp(
                port = mcpPort,
                token = token,
                payload = """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"display_cancel","arguments":{}}}"""
            )
            val cancelText = cancelResp["result"]!!.jsonObject["content"]!!.jsonArray[0]
                .jsonObject["text"]!!.jsonPrimitive.content
            val cancelObj = json.parseToJsonElement(cancelText).jsonObject
            assertTrue(cancelObj["aborted"]!!.jsonPrimitive.boolean)

            // 7. Live resize & rotation via display_set_mode updates cached logical dimensions
            val modeResp = postMcp(
                port = mcpPort,
                token = token,
                payload = """{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"display_set_mode","arguments":{"width":1280,"height":720,"dpi":240,"rotation":90}}}"""
            )
            val modeText = modeResp["result"]!!.jsonObject["content"]!!.jsonArray[0]
                .jsonObject["text"]!!.jsonPrimitive.content
            val modeObj = json.parseToJsonElement(modeText).jsonObject
            assertTrue(modeObj["resized"]!!.jsonPrimitive.boolean)
            assertEquals(1280, modeObj["width"]!!.jsonPrimitive.int)
            assertEquals(720, modeObj["height"]!!.jsonPrimitive.int)
            assertEquals(90, modeObj["rotation"]!!.jsonPrimitive.int)

            // 8. Sensitive status check
            val sensResp = postMcp(
                port = mcpPort,
                token = token,
                payload = """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"display_sensitive_status","arguments":{}}}"""
            )
            val sensText = sensResp["result"]!!.jsonObject["content"]!!.jsonArray[0]
                .jsonObject["text"]!!.jsonPrimitive.content
            val sensObj = json.parseToJsonElement(sensText).jsonObject
            assertFalse(sensObj["sensitive"]!!.jsonPrimitive.boolean)

            // 9. Annotation overlay add + clear (pure JVM manager works without Android Context)
            val annAddResp = postMcp(
                port = mcpPort,
                token = token,
                payload = """{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"display_annotate","arguments":{"action":"add","shape":"circle","x":0.5,"y":0.5,"radius":0.08,"text":"Tap here","color":"#00E5FF","ttl_ms":4000}}}"""
            )
            val annAddObj = json.parseToJsonElement(
                annAddResp["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
            ).jsonObject
            assertTrue(annAddObj["ok"]!!.jsonPrimitive.boolean)
            assertEquals(1, annAddObj["added"]!!.jsonPrimitive.int)

            val annClearResp = postMcp(
                port = mcpPort,
                token = token,
                payload = """{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"display_annotate","arguments":{"action":"clear"}}}"""
            )
            val annClearObj = json.parseToJsonElement(
                annClearResp["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
            ).jsonObject
            assertTrue(annClearObj["ok"]!!.jsonPrimitive.boolean)
            assertEquals(0, annClearObj["active"]!!.jsonPrimitive.int)

            // 10. Adaptive wait_until_changed returns immediately with waited_ms metadata
            val fastResp = postMcp(
                port = mcpPort,
                token = token,
                payload = """{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"input_tap","arguments":{"x":0.5,"y":0.5,"normalized":true,"return_screen":true,"wait_until_changed":true,"timeout_ms":350}}}"""
            )
            val fastMeta = json.parseToJsonElement(
                fastResp["result"]!!.jsonObject["content"]!!.jsonArray[2].jsonObject["text"]!!.jsonPrimitive.content
            ).jsonObject
            assertTrue(fastMeta.containsKey("waited_ms"))
            assertTrue(fastMeta["waited_ms"]!!.jsonPrimitive.int >= 0)
        } finally {
            running.set(false)
            engine.stop()
            daemonClient.close()
            runCatching { daemonServer.close() }
            daemonThread.join(1000)
            sandboxDir.deleteRecursively()
        }
    }

    private fun writeJson(out: DataOutputStream, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        out.writeInt(1 + bytes.size)
        out.writeByte(VdDaemonClient.TYPE_JSON.toInt())
        out.write(bytes)
        out.flush()
    }

    private fun postMcp(
        port: Int,
        token: String,
        payload: String,
        headers: Map<String, String> = emptyMap()
    ): JsonObject {
        val conn = URI("http://127.0.0.1:$port/mcp").toURL().openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 3000
        conn.readTimeout = 5000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Authorization", "Bearer $token")
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        conn.outputStream.use { it.write(payload.toByteArray(StandardCharsets.UTF_8)) }
        val text = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        conn.disconnect()
        return json.parseToJsonElement(text).jsonObject
    }
}
