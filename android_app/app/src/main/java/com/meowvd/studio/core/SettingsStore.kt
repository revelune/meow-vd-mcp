package com.meowvd.studio.core

import android.content.Context
import android.content.SharedPreferences
import android.system.Os
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.SecureRandom

data class AppSettings(
    val mcpPort: Int = DEFAULT_MCP_PORT,
    val mcpBearerToken: String = "",
    val autoRequestShizuku: Boolean = true,
    val autoStartOnBoot: Boolean = false,
    val autoStartMcp: Boolean = false,
    val autoStartTunnel: Boolean = false,
    val cfBoundDomain: String = "",
    val cfProtocol: String = PROTOCOL_HTTP2,
    val cfHasToken: Boolean = false,
    val cfTokenShortId: String = "",
    val vdWidth: Int = 720,
    val vdHeight: Int = 1280,
    val vdDpi: Int = 240,
    val vdFps: Int = 15,
    val vdQuality: Int = 75,
    val vdKeepAwake: Boolean = true,
    val vdHaptics: Boolean = true,
    val themeMode: String = THEME_SYSTEM,
    val hookEnabled: Boolean = false,
    val hookLifecycle: Boolean = true,
    val hookTouch: Boolean = false,
    val hookWebView: Boolean = true,
    val hookTargetPackages: String = ""
) {
    companion object {
        const val DEFAULT_MCP_PORT = 8765
        const val PROTOCOL_HTTP2 = "http2"
        const val PROTOCOL_QUIC = "quic"
        const val THEME_SYSTEM = "system"
        const val THEME_LIGHT = "light"
        const val THEME_DARK = "dark"
    }
}

class SettingsStore(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val tokenFile: File = File(appContext.noBackupFilesDir, CF_TOKEN_FILENAME)
    private val tokenLock = Any()

    private val _settings: MutableStateFlow<AppSettings>
    val settings: StateFlow<AppSettings>

    init {
        _settings = MutableStateFlow(loadSettings())
        settings = _settings.asStateFlow()
    }

    private fun loadSettings(): AppSettings {
        var bearerToken = prefs.getString(KEY_MCP_BEARER_TOKEN, "").orEmpty()
        if (bearerToken.isBlank()) {
            bearerToken = generateBearerToken()
            prefs.edit().putString(KEY_MCP_BEARER_TOKEN, bearerToken).apply()
        }

        val hasToken = synchronized(tokenLock) {
            tokenFile.exists() && tokenFile.length() > 0L
        }
        val storedShortId = if (hasToken) {
            prefs.getString(KEY_CF_TOKEN_SHORT_ID, "").orEmpty()
        } else {
            ""
        }

        return AppSettings(
            mcpPort = sanitizePort(prefs.getInt(KEY_MCP_PORT, AppSettings.DEFAULT_MCP_PORT)),
            mcpBearerToken = bearerToken,
            autoRequestShizuku = prefs.getBoolean(KEY_AUTO_REQUEST_SHIZUKU, true),
            autoStartOnBoot = prefs.getBoolean(KEY_AUTO_START_ON_BOOT, false),
            autoStartMcp = prefs.getBoolean(KEY_AUTO_START_MCP, false),
            autoStartTunnel = prefs.getBoolean(KEY_AUTO_START_TUNNEL, false),
            cfBoundDomain = prefs.getString(KEY_CF_BOUND_DOMAIN, "").orEmpty(),
            cfProtocol = sanitizeProtocol(prefs.getString(KEY_CF_PROTOCOL, AppSettings.PROTOCOL_HTTP2).orEmpty()),
            cfHasToken = hasToken,
            cfTokenShortId = storedShortId,
            vdWidth = prefs.getInt(KEY_VD_WIDTH, 720).coerceIn(240, 3840),
            vdHeight = prefs.getInt(KEY_VD_HEIGHT, 1280).coerceIn(240, 3840),
            vdDpi = prefs.getInt(KEY_VD_DPI, 240).coerceIn(120, 640),
            vdFps = prefs.getInt(KEY_VD_FPS, 15).coerceIn(1, 60),
            vdQuality = prefs.getInt(KEY_VD_QUALITY, 75).coerceIn(10, 100),
            vdKeepAwake = prefs.getBoolean(KEY_VD_KEEP_AWAKE, true),
            vdHaptics = prefs.getBoolean(KEY_VD_HAPTICS, true),
            themeMode = sanitizeThemeMode(prefs.getString(KEY_THEME_MODE, AppSettings.THEME_SYSTEM).orEmpty()),
            hookEnabled = prefs.getBoolean(KEY_HOOK_ENABLED, false),
            hookLifecycle = prefs.getBoolean(KEY_HOOK_LIFECYCLE, true),
            hookTouch = prefs.getBoolean(KEY_HOOK_TOUCH, false),
            hookWebView = prefs.getBoolean(KEY_HOOK_WEBVIEW, true),
            hookTargetPackages = prefs.getString(KEY_HOOK_TARGET_PACKAGES, "").orEmpty()
        )
    }

    fun updateMcpPort(port: Int) {
        val safePort = sanitizePort(port)
        prefs.edit().putInt(KEY_MCP_PORT, safePort).apply()
        _settings.update { it.copy(mcpPort = safePort) }
    }

    fun rotateBearerToken(): String {
        val newToken = generateBearerToken()
        prefs.edit().putString(KEY_MCP_BEARER_TOKEN, newToken).apply()
        _settings.update { it.copy(mcpBearerToken = newToken) }
        return newToken
    }

    fun updateAutoRequestShizuku(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_REQUEST_SHIZUKU, enabled).apply()
        _settings.update { it.copy(autoRequestShizuku = enabled) }
    }

    fun updateAutoStartOnBoot(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_START_ON_BOOT, enabled).apply()
        _settings.update { it.copy(autoStartOnBoot = enabled) }
    }

    fun updateAutoStartMcp(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_START_MCP, enabled).apply()
        _settings.update { it.copy(autoStartMcp = enabled) }
    }

    fun updateAutoStartTunnel(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_START_TUNNEL, enabled).apply()
        _settings.update { it.copy(autoStartTunnel = enabled) }
    }

    fun updateCfBoundDomain(domain: String) {
        val cleaned = sanitizeDomain(domain)
        prefs.edit().putString(KEY_CF_BOUND_DOMAIN, cleaned).apply()
        _settings.update { it.copy(cfBoundDomain = cleaned) }
    }

    fun updateCfProtocol(protocol: String) {
        val safeProtocol = sanitizeProtocol(protocol)
        prefs.edit().putString(KEY_CF_PROTOCOL, safeProtocol).apply()
        _settings.update { it.copy(cfProtocol = safeProtocol) }
    }

    fun updateVirtualDisplay(
        width: Int = _settings.value.vdWidth,
        height: Int = _settings.value.vdHeight,
        dpi: Int = _settings.value.vdDpi,
        fps: Int = _settings.value.vdFps,
        quality: Int = _settings.value.vdQuality,
        keepAwake: Boolean = _settings.value.vdKeepAwake,
        haptics: Boolean = _settings.value.vdHaptics
    ) {
        val w = width.coerceIn(240, 3840)
        val h = height.coerceIn(240, 3840)
        val d = dpi.coerceIn(120, 640)
        val f = fps.coerceIn(1, 60)
        val q = quality.coerceIn(10, 100)
        prefs.edit()
            .putInt(KEY_VD_WIDTH, w)
            .putInt(KEY_VD_HEIGHT, h)
            .putInt(KEY_VD_DPI, d)
            .putInt(KEY_VD_FPS, f)
            .putInt(KEY_VD_QUALITY, q)
            .putBoolean(KEY_VD_KEEP_AWAKE, keepAwake)
            .putBoolean(KEY_VD_HAPTICS, haptics)
            .apply()
        _settings.update {
            it.copy(
                vdWidth = w,
                vdHeight = h,
                vdDpi = d,
                vdFps = f,
                vdQuality = q,
                vdKeepAwake = keepAwake,
                vdHaptics = haptics
            )
        }
    }

    fun updateThemeMode(mode: String) {
        val safeMode = sanitizeThemeMode(mode)
        prefs.edit().putString(KEY_THEME_MODE, safeMode).apply()
        _settings.update { it.copy(themeMode = safeMode) }
    }

    fun updateHookConfig(
        enabled: Boolean = _settings.value.hookEnabled,
        lifecycle: Boolean = _settings.value.hookLifecycle,
        touch: Boolean = _settings.value.hookTouch,
        webView: Boolean = _settings.value.hookWebView,
        targetPackages: String = _settings.value.hookTargetPackages
    ) {
        val cleanedPackages = targetPackages.trim()
        prefs.edit()
            .putBoolean(KEY_HOOK_ENABLED, enabled)
            .putBoolean(KEY_HOOK_LIFECYCLE, lifecycle)
            .putBoolean(KEY_HOOK_TOUCH, touch)
            .putBoolean(KEY_HOOK_WEBVIEW, webView)
            .putString(KEY_HOOK_TARGET_PACKAGES, cleanedPackages)
            .apply()
        _settings.update {
            it.copy(
                hookEnabled = enabled,
                hookLifecycle = lifecycle,
                hookTouch = touch,
                hookWebView = webView,
                hookTargetPackages = cleanedPackages
            )
        }
    }

    fun saveCfToken(raw: String, shortId: String = "") {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            clearCfToken()
            return
        }
        val derivedShortId = shortId.trim().ifEmpty { trimmed.take(8) }
        synchronized(tokenLock) {
            val parent = tokenFile.parentFile ?: appContext.noBackupFilesDir
            if (!parent.exists()) parent.mkdirs()
            val tmpFile = File(parent, "$CF_TOKEN_FILENAME.tmp")
            tmpFile.writeBytes(trimmed.toByteArray(StandardCharsets.UTF_8))
            applyOwnerOnlyMode(tmpFile)
            if (!tmpFile.renameTo(tokenFile)) {
                tokenFile.writeBytes(trimmed.toByteArray(StandardCharsets.UTF_8))
                tmpFile.delete()
            }
            applyOwnerOnlyMode(tokenFile)
        }
        prefs.edit()
            .putBoolean(KEY_CF_HAS_TOKEN, true)
            .putString(KEY_CF_TOKEN_SHORT_ID, derivedShortId)
            .apply()
        _settings.update { it.copy(cfHasToken = true, cfTokenShortId = derivedShortId) }
    }

    fun readCfToken(): String = synchronized(tokenLock) {
        if (!tokenFile.exists()) return@synchronized ""
        runCatching { tokenFile.readText(StandardCharsets.UTF_8).trim() }.getOrDefault("")
    }

    fun clearCfToken() {
        synchronized(tokenLock) {
            if (tokenFile.exists()) {
                runCatching {
                    tokenFile.writeBytes(ByteArray(tokenFile.length().coerceAtMost(4096L).toInt()))
                }
                tokenFile.delete()
            }
        }
        prefs.edit()
            .putBoolean(KEY_CF_HAS_TOKEN, false)
            .putString(KEY_CF_TOKEN_SHORT_ID, "")
            .apply()
        _settings.update { it.copy(cfHasToken = false, cfTokenShortId = "") }
    }

    private fun applyOwnerOnlyMode(file: File) {
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setExecutable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
        runCatching { Os.chmod(file.absolutePath, MODE_0600) }
    }

    private fun sanitizePort(port: Int): Int =
        if (port in 1024..65535) port else AppSettings.DEFAULT_MCP_PORT

    private fun sanitizeProtocol(protocol: String): String =
        if (protocol.trim().lowercase() == AppSettings.PROTOCOL_QUIC) AppSettings.PROTOCOL_QUIC else AppSettings.PROTOCOL_HTTP2

    private fun sanitizeThemeMode(mode: String): String = when (mode.trim().lowercase()) {
        AppSettings.THEME_LIGHT -> AppSettings.THEME_LIGHT
        AppSettings.THEME_DARK -> AppSettings.THEME_DARK
        else -> AppSettings.THEME_SYSTEM
    }

    private fun sanitizeDomain(raw: String): String = raw.trim()
        .removePrefix("https://")
        .removePrefix("http://")
        .substringBefore("/")
        .trim()
        .lowercase()

    private fun generateBearerToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val sb = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val v = byte.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    companion object {
        const val PREFS_NAME = "meowvd_settings"
        private const val CF_TOKEN_FILENAME = "cf_tunnel_token.secret"
        private const val MODE_0600 = 0x180
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        private const val KEY_MCP_PORT = "mcp_port"
        private const val KEY_MCP_BEARER_TOKEN = "mcp_bearer_token"
        private const val KEY_AUTO_REQUEST_SHIZUKU = "auto_request_shizuku"
        private const val KEY_AUTO_START_ON_BOOT = "auto_start_on_boot"
        private const val KEY_AUTO_START_MCP = "auto_start_mcp"
        private const val KEY_AUTO_START_TUNNEL = "auto_start_tunnel"
        private const val KEY_CF_BOUND_DOMAIN = "cf_bound_domain"
        private const val KEY_CF_PROTOCOL = "cf_protocol"
        private const val KEY_CF_HAS_TOKEN = "cf_has_token"
        private const val KEY_CF_TOKEN_SHORT_ID = "cf_token_short_id"
        private const val KEY_VD_WIDTH = "vd_width"
        private const val KEY_VD_HEIGHT = "vd_height"
        private const val KEY_VD_DPI = "vd_dpi"
        private const val KEY_VD_FPS = "vd_fps"
        private const val KEY_VD_QUALITY = "vd_quality"
        private const val KEY_VD_KEEP_AWAKE = "vd_keep_awake"
        private const val KEY_VD_HAPTICS = "vd_haptics"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_HOOK_ENABLED = "hook_enabled"
        private const val KEY_HOOK_LIFECYCLE = "hook_lifecycle"
        private const val KEY_HOOK_TOUCH = "hook_touch"
        private const val KEY_HOOK_WEBVIEW = "hook_webview"
        private const val KEY_HOOK_TARGET_PACKAGES = "hook_target_packages"
    }
}
