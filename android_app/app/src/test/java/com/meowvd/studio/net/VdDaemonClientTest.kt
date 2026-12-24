package com.meowvd.studio.net

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread

class VdDaemonClientTest {

    @Test
    fun diagnosticsAndDualFrameScreenshotMatchIpcServerWireFormat() = runTest {
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())
        val server = ServerSocket(0)
        val serverThread = thread(start = true, isDaemon = true) {
            server.use { ss ->
                ss.accept().use { sock ->
                    val inp = DataInputStream(sock.getInputStream())
                    val out = DataOutputStream(sock.getOutputStream())
                    repeat(2) {
                        val len = inp.readInt()
                        val type = inp.readByte()
                        assertEquals(VdDaemonClient.TYPE_JSON, type)
                        val body = ByteArray(len - 1)
                        inp.readFully(body)
                        val reqStr = body.toString(StandardCharsets.UTF_8)
                        if (reqStr.contains("display.diagnostics")) {
                            val resp = """{"id":1,"result":{"uid":2000,"sdk_int":36,"width":720,"height":1280}}"""
                                .toByteArray(StandardCharsets.UTF_8)
                            out.writeInt(1 + resp.size)
                            out.writeByte(VdDaemonClient.TYPE_JSON.toInt())
                            out.write(resp)
                            out.flush()
                        } else if (reqStr.contains("display.screenshot")) {
                            val meta = """{"width":720,"height":1280,"rotation":0,"format":"jpeg"}"""
                                .toByteArray(StandardCharsets.UTF_8)
                            out.writeInt(1 + meta.size)
                            out.writeByte(VdDaemonClient.TYPE_JSON.toInt())
                            out.write(meta)
                            out.writeInt(1 + fakeJpeg.size)
                            out.writeByte(VdDaemonClient.TYPE_BIN.toInt())
                            out.write(fakeJpeg)
                            out.flush()
                        }
                    }
                }
            }
        }

        VdDaemonClient(host = "127.0.0.1", port = server.localPort).use { client ->
            val diag = client.diagnostics()
            assertEquals(2000, diag["uid"]?.jsonPrimitive?.int)
            assertEquals(720, diag["width"]?.jsonPrimitive?.int)

            val shot = client.captureScreenshot(quality = 80, maxDimension = 1280)
            assertEquals(720, shot.width)
            assertEquals(1280, shot.height)
            assertEquals("jpeg", shot.format)
            assertArrayEquals(fakeJpeg, shot.jpegBytes)
        }
        serverThread.join(2000)
        assertTrue(!serverThread.isAlive)
    }
}
