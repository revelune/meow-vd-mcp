package com.meowvd.studio.service

import android.os.Process
import com.meowvd.studio.IMeowShellService
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Shizuku UserService running with UID 2000 (ADB shell) or UID 0 (Root/Sui).
 * Launches vd-daemon directly via ProcessBuilder (no sh -c interpolation) with bounded timeouts.
 */
class MeowShellService : IMeowShellService.Stub() {

    @Volatile
    private var daemonProcess: java.lang.Process? = null

    override fun destroy() {
        stopDaemon()
        exitProcess(0)
    }

    override fun getUid(): Int = Process.myUid()

    override fun execCommand(command: String): String {
        return try {
            val pb = ProcessBuilder("/system/bin/sh", "-c", command).redirectErrorStream(true)
            val proc = pb.start()
            val outBuf = StringBuilder()
            val reader = Thread {
                runCatching {
                    proc.inputStream.bufferedReader().use { br ->
                        val chunk = CharArray(2048)
                        var total = 0
                        while (total < MAX_CMD_OUTPUT_CHARS) {
                            val n = br.read(chunk)
                            if (n <= 0) break
                            val keep = n.coerceAtMost(MAX_CMD_OUTPUT_CHARS - total)
                            outBuf.append(chunk, 0, keep)
                            total += keep
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val finished = proc.waitFor(20, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                proc.waitFor(2, TimeUnit.SECONDS)
            }
            reader.join(500)
            val code = if (finished) runCatching { proc.exitValue() }.getOrDefault(-1) else -124
            "EXIT=$code\n$outBuf"
        } catch (t: Throwable) {
            "EXIT=-1\n${t.javaClass.simpleName}: ${t.message}"
        }
    }

    @Synchronized
    override fun startDaemon(dexPath: String, listenAddr: String): Boolean {
        if (isDaemonRunning()) return true
        return try {
            val safeListen = listenAddr.trim().ifBlank { "127.0.0.1:18765" }
            if (!LISTEN_REGEX.matches(safeListen)) return false

            val tmpDex = File("/data/local/tmp/vd-daemon.dex")
            val src = File(dexPath)
            if (src.exists() && src.canRead() && !Files.isSymbolicLink(src.toPath())) {
                if (Files.isSymbolicLink(tmpDex.toPath())) tmpDex.delete()
                src.copyTo(tmpDex, overwrite = true)
                tmpDex.setReadable(false, false)
                tmpDex.setReadable(true, true)
                tmpDex.setWritable(false, false)
                tmpDex.setWritable(true, true)
            }
            val effectiveDex = if (tmpDex.exists()) tmpDex.absolutePath else dexPath
            val pb = ProcessBuilder(
                "/system/bin/app_process",
                "/",
                "com.meowvd.daemon.Main",
                "--listen",
                safeListen
            )
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.to(File("/dev/null")))
            pb.environment()["CLASSPATH"] = effectiveDex
            daemonProcess = pb.start()
            true
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    override fun stopDaemon(): Boolean {
        return try {
            daemonProcess?.let { p ->
                p.destroy()
                if (!p.waitFor(2, TimeUnit.SECONDS)) {
                    p.destroyForcibly()
                    p.waitFor(2, TimeUnit.SECONDS)
                }
            }
            daemonProcess = null
            runCatching {
                ProcessBuilder("/system/bin/pkill", "-f", "[c]om.meowvd.daemon.Main")
                    .redirectOutput(ProcessBuilder.Redirect.to(File("/dev/null")))
                    .redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
                    .start()
                    .waitFor(3, TimeUnit.SECONDS)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun isDaemonRunning(): Boolean {
        val p = daemonProcess
        if (p != null && p.isAlive) return true
        return try {
            val check = ProcessBuilder("/system/bin/pgrep", "-f", "[c]om.meowvd.daemon.Main")
                .redirectErrorStream(true)
                .start()
            val out = check.inputStream.bufferedReader().readText().trim()
            check.waitFor(3, TimeUnit.SECONDS)
            out.isNotEmpty()
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        private val LISTEN_REGEX = Regex("^[0-9a-zA-Z.\\-:]{1,64}:[0-9]{2,5}$")
        private const val MAX_CMD_OUTPUT_CHARS = 65_536
    }
}
