package com.meowvd.studio

import android.content.Context
import android.os.Process
import java.io.File
import java.io.FileOutputStream
import kotlin.system.exitProcess

class MeowShellService : IMeowShellService.Stub {
    constructor() : super()
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : super()

    override fun destroy() {
        exitProcess(0)
    }

    override fun getUid(): Int = Process.myUid()

    override fun exec(cmd: String): String {
        return try {
            val proc = ProcessBuilder("/system/bin/sh", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            out
        } catch (t: Throwable) {
            "ERROR: ${t.message}"
        }
    }

    override fun writeFile(path: String, data: ByteArray, mode: String): Boolean {
        return try {
            val f = File(path)
            f.parentFile?.mkdirs()
            FileOutputStream(f).use { it.write(data) }
            Runtime.getRuntime().exec(arrayOf("/system/bin/chmod", mode, path)).waitFor()
            true
        } catch (_: Throwable) {
            false
        }
    }
}
