package com.meowvd.studio.hook

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri

/**
 * Exported read-only ContentProvider that lets LSPosed HookBridge read live hook toggles
 * from target processes without relying on deprecated XSharedPreferences.
 */
class HookConfigProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.meowvd.studio.hookconfig"
        val CONTENT_URI: Uri = Uri.parse("content://$AUTHORITY/config")
    }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val ctx = context ?: return null
        val prefs = ctx.getSharedPreferences("meowvd_settings", Context.MODE_PRIVATE)
        val cursor = MatrixCursor(
            arrayOf(
                "hook_enabled",
                "hook_lifecycle",
                "hook_touch",
                "hook_webview",
                "mcp_port",
                "target_packages"
            )
        )
        cursor.addRow(
            arrayOf<Any>(
                if (prefs.getBoolean("hook_enabled", false)) 1 else 0,
                if (prefs.getBoolean("hook_lifecycle", true)) 1 else 0,
                if (prefs.getBoolean("hook_touch", false)) 1 else 0,
                if (prefs.getBoolean("hook_webview", true)) 1 else 0,
                prefs.getInt("mcp_port", 8765),
                prefs.getString("hook_target_packages", "") ?: ""
            )
        )
        return cursor
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.item/vnd.com.meowvd.studio.hookconfig"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
