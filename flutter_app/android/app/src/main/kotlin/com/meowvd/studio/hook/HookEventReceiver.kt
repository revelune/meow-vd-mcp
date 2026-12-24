package com.meowvd.studio.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.ArrayDeque

object HookEventStore {
    private const val MAX_EVENTS = 500
    private val buffer = ArrayDeque<Map<String, Any?>>(MAX_EVENTS)

    @Synchronized
    fun add(event: Map<String, Any?>) {
        if (buffer.size >= MAX_EVENTS) {
            buffer.removeFirst()
        }
        buffer.addLast(event)
    }

    @Synchronized
    fun list(pkg: String? = null, kind: String? = null, limit: Int = 80): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>()
        val iter = buffer.descendingIterator()
        while (iter.hasNext() && out.size < limit) {
            val item = iter.next()
            if (!pkg.isNullOrBlank() && item["package"] != pkg) continue
            if (!kind.isNullOrBlank() && item["kind"] != kind) continue
            out.add(item)
        }
        return out
    }

    @Synchronized
    fun clear() {
        buffer.clear()
    }
}

class HookEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.meowvd.studio.ACTION_HOOK_EVENT") return
        HookEventStore.add(
            mapOf(
                "ts" to intent.getLongExtra("ts", System.currentTimeMillis()),
                "package" to (intent.getStringExtra("package") ?: "unknown"),
                "kind" to (intent.getStringExtra("kind") ?: "info"),
                "summary" to (intent.getStringExtra("summary") ?: ""),
                "data" to (intent.getStringExtra("data") ?: "{}"),
            )
        )
    }
}
