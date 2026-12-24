package com.meowvd.studio

import android.content.Context
import java.io.File
import java.util.concurrent.Executors
import java.util.regex.Pattern

class CloudflaredManager(private val context: Context) {
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var process: Process? = null
    @Volatile private var state: String = "stopped"
    @Volatile private var mode: String = "quick"
    @Volatile private var publicUrl: String = ""
    @Volatile private var lastError: String = ""
    @Volatile private var metricsPort: Int = 49312

    private val urlRegex = Pattern.compile("""https://[a-zA-Z0-9-]+\.trycloudflare\.com""")

    fun binaryFile(): File = File(context.applicationInfo.nativeLibraryDir, "libcloudflared.so")

    fun start(
        mode: String = "quick",
        targetUrl: String = "http://127.0.0.1:8765",
        token: String = "",
        hostname: String = "",
        metricsPort: Int = 49312,
    ): Map<String, Any?> {
        stop()
        val bin = binaryFile()
        if (!bin.exists()) {
            state = "error"
            lastError = "APK 未内置 libcloudflared.so (请使用 ARM64 正式构建包)"
            return status()
        }

        this.mode = mode
        this.metricsPort = metricsPort
        this.publicUrl = if (mode == "named" && hostname.isNotBlank()) {
            if (hostname.startsWith("http")) hostname else "https://$hostname"
        } else ""
        this.lastError = ""
        this.state = "starting"

        val args = mutableListOf(
            bin.absolutePath,
            "tunnel",
            "--no-autoupdate",
            "--protocol", "http2",
            "--edge-ip-version", "4",
            "--metrics", "127.0.0.1:$metricsPort",
        )
        if (mode == "named" && token.isNotBlank()) {
            args.addAll(listOf("run", "--token", token))
        } else {
            args.addAll(listOf("--url", targetUrl))
        }

        try {
            val pb = ProcessBuilder(args).redirectErrorStream(true)
            pb.environment()["NO_PROXY"] = "127.0.0.1,localhost"
            pb.environment()["no_proxy"] = "127.0.0.1,localhost"
            pb.environment()["SSL_CERT_DIR"] = "/system/etc/security/cacerts"
            val p = pb.start()
            process = p
            state = "running"

            io.execute {
                try {
                    p.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
    private val urlRegex = Pattern.compile("""https://[a-zA-Z0-9-]+\.trycloudflare\.com""")
                            if (m.find() && publicUrl.isEmpty()) {
                                publicUrl = m.group(0) ?: ""
                            }
                            if (line.contains("ERR", ignoreCase = true) || line.contains("failed", ignoreCase = true)) {
                                lastError = line.take(200)
                            }
                        }
                    }
                } catch (_: Throwable) {}
                if (process === p) {
                    state = "stopped"
                    process = null
                }
            }
        } catch (t: Throwable) {
            state = "error"
            lastError = t.message ?: "启动 cloudflared 失败"
        }
        return status()
    }

    fun stop(): Map<String, Any?> {
        try {
            process?.destroy()
            process?.destroyForcibly()
        } catch (_: Throwable) {}
        process = null
        state = "stopped"
        publicUrl = ""
        return status()
    }

    fun status(): Map<String, Any?> {
        val alive = process?.isAlive == true
        if (!alive && state == "running") {
            state = "stopped"
        }
        return mapOf(
            "state" to state,
            "mode" to mode,
            "public_url" to publicUrl,
            "last_error" to lastError,
            "metrics_port" to metricsPort,
            "binary_exists" to binaryFile().exists(),
        )
    }
}
