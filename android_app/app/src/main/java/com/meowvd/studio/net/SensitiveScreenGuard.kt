package com.meowvd.studio.net

import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Shared sensitive-screen policy helper for McpServerEngine and daemon error handling.
 * Mirrors daemon/src/com/meowvd/daemon/SensitiveScreenDetector.java and adds customizable
 * allowlist/denylist overrides plus agent-facing error parsing/guidance formatting.
 */
object SensitiveScreenGuard {

    const val BLOCKED_PREFIX: String = "SENSITIVE_SCREEN_BLOCKED"

    data class Result(
        val sensitive: Boolean,
        val reason: String,
        val matchedPackage: String,
        val matchedActivity: String,
        val hasPasswordField: Boolean
    )

    val DEFAULT_SENSITIVE_PACKAGES: Set<String> = setOf(
        // Banking (China & Global)
        "com.icbc",
        "com.ccb",
        "com.chinamworld.main",
        "com.chinamworld.bocmbci",
        "com.android.bankabc",
        "com.bankcomm",
        "cmb.pb",
        "com.cgbchina",
        "com.spdb",
        "com.ecitic.bank",
        "com.cebbank",
        "com.cib.cibmb",
        "com.hxb",
        "com.cmbc",
        "com.yitong.mbank",
        "com.psbc",
        "com.mybank",
        "com.webank",
        "com.pingan.paces",
        "com.unionpay",
        "com.chase.sig.android",
        "com.infonow.bofa",
        "com.wf.wellsfargomobile",
        "com.citi.citimobile",
        "com.americanexpress.android.acctsvcs.us",
        "com.konylabs.capitalone",
        "com.hsbc.hsbcukmobilebanking",
        "uk.co.hsbc",
        "com.barclays.android",
        "com.revolut.revolut",
        "com.nu.production",
        "co.uk.getmondo",
        "com.starlingbank.android",
        // Payments & Wallets (WeChat Pay is matched via activity keywords so chat stays usable)
        "com.eg.android.alipaygphone",
        "com.eg.android.alipaygphonerc",
        "hk.alipay.wallet",
        "com.alipay",
        "com.tenpay",
        "com.tencent.wallet",
        "com.google.android.apps.walletnfcrel",
        "com.google.android.apps.nbu.paisa.user",
        "com.google.android.gms.wallet",
        "com.google.android.gms.pay",
        "com.samsung.android.spay",
        "com.huawei.wallet",
        "com.mipay.wallet",
        "com.xiaomi.payment",
        "com.finshell.wallet",
        "com.oppo.pay",
        "com.vivo.wallet",
        "com.jd.jrapp",
        "com.paypal.android.p2pmobile",
        "com.venmo",
        "com.squareup.cash",
        "com.coinbase.android",
        "com.binance.dev",
        "com.okinc.okex.gp",
        // Password managers & 2FA authenticators
        "com.x8bit.bitwarden",
        "com.onepassword.android",
        "com.agilebits.onepassword",
        "keepass2android.keepass2android",
        "keepass2android.keepass2android_nonet",
        "com.kunzisoft.keepass.free",
        "com.kunzisoft.keepass.libre",
        "com.kunzisoft.keepass.pro",
        "com.android.keepass",
        "com.dashlane",
        "com.lastpass.lpandroid",
        "proton.android.pass",
        "io.enpass.app",
        "com.nordpass.android.app.password.manager",
        "com.google.android.apps.authenticator2",
        "com.azure.authenticator",
        "com.authy.authy",
        "org.fedorahosted.freeotp",
        "com.beemdevelopment.aegis",
        "me.jmh.authenticatorpro",
        // Android Keyguard, Lockscreen, Biometrics & Credential confirmation
        "com.android.keyguard",
        "com.google.android.keyguard",
        "com.android.biometrics",
        "com.google.android.biometrics",
        "com.android.settings.password",
        "com.android.credentialmanager",
        "com.google.android.gms.auth"
    )

    val DEFAULT_SENSITIVE_PREFIXES: Set<String> = setOf(
        "com.alipay.",
        "com.tenpay.",
        "com.icbc.",
        "com.ccb.",
        "com.chinamworld.",
        "com.bankcomm.",
        "com.cgbchina.",
        "com.cebbank.",
        "com.ecitic.bank.",
        "com.chase.",
        "com.citi.",
        "com.hsbc.",
        "com.barclays.",
        "com.revolut.",
        "com.paypal.",
        "com.coinbase.",
        "com.binance.",
        "com.okinc.",
        "keepass2android.",
        "com.kunzisoft.keepass.",
        "com.google.android.gms.wallet.",
        "com.google.android.gms.auth."
    )

    val DEFAULT_ACTIVITY_KEYWORDS: Set<String> = setOf(
        "pay",
        "cashier",
        "password",
        "lock",
        "pin",
        "biometric",
        "keyguard",
        "wallet",
        "bank",
        "auth",
        "verify",
        "credential",
        "otp"
    )

    private val strongActivitySubstrings: List<String> = listOf(
        "cashier",
        "password",
        "passwd",
        "passcode",
        "keyguard",
        "biometric",
        "credential",
        "lockscreen",
        "applock",
        "unlock",
        "wallet",
        "bank",
        "verify",
        "alipay",
        "wechatpay",
        "tenpay",
        "payment",
        "pincode",
        "bouncer",
        "remittance"
    )

    private val exactActivityTokens: Set<String> = setOf(
        "pay",
        "payment",
        "payments",
        "cashier",
        "password",
        "passwd",
        "passcode",
        "lock",
        "unlock",
        "lockscreen",
        "applock",
        "pin",
        "pincode",
        "biometric",
        "biometrics",
        "keyguard",
        "wallet",
        "bank",
        "banking",
        "auth",
        "oauth",
        "authenticate",
        "authentication",
        "authenticator",
        "authorize",
        "authorization",
        "verify",
        "verification",
        "credential",
        "credentials",
        "otp",
        "totp",
        "hotp",
        "mfa",
        "bouncer",
        "checkout",
        "remit",
        "remittance"
    )

    private val safePinPrefixes: List<String> = listOf(
        "pincode",
        "pinentry",
        "pininput",
        "pinpad",
        "pinlock",
        "pinscreen",
        "pinverify",
        "pindialog",
        "pinactivity",
        "pinauth",
        "pincheck"
    )

    private val customDenylist = CopyOnWriteArraySet<String>()
    private val customAllowlist = CopyOnWriteArraySet<String>()

    private val blockedReasonRegex = Regex(
        """SENSITIVE_SCREEN_BLOCKED\s*:\s*([^(\r\n]+)"""
    )
    private val blockedPackageRegex = Regex(
        """\(\s*pkg\s*=\s*([^)\s]+)\s*\)"""
    )

    fun setCustomDenylist(packages: Collection<String>) {
        customDenylist.clear()
        packages.mapNotNull(::normalizeEntry).forEach(customDenylist::add)
    }

    fun setCustomAllowlist(packages: Collection<String>) {
        customAllowlist.clear()
        packages.mapNotNull(::normalizeEntry).forEach(customAllowlist::add)
    }

    fun addDeniedPackage(packageName: String) {
        normalizeEntry(packageName)?.let(customDenylist::add)
    }

    fun removeDeniedPackage(packageName: String) {
        normalizeEntry(packageName)?.let(customDenylist::remove)
    }

    fun addAllowedPackage(packageName: String) {
        normalizeEntry(packageName)?.let(customAllowlist::add)
    }

    fun removeAllowedPackage(packageName: String) {
        normalizeEntry(packageName)?.let(customAllowlist::remove)
    }

    fun getCustomDenylist(): Set<String> = customDenylist.toSet()

    fun getCustomAllowlist(): Set<String> = customAllowlist.toSet()

    fun resetCustomRules() {
        customDenylist.clear()
        customAllowlist.clear()
    }

    /**
     * Checks whether the current screen is sensitive.
     * Precedence (fail-closed):
     * 1. Custom denylist (blocks even if also allowlisted).
     * 2. Visible password field (always blocks, even on allowlisted apps).
     * 3. Custom allowlist (suppresses default package/activity heuristics).
     * 4. Default sensitive packages/prefixes and activity keyword heuristics.
     */
    fun check(
        packageName: String?,
        activityName: String? = null,
        hasPasswordField: Boolean = false,
        allowlist: Set<String> = getCustomAllowlist(),
        denylist: Set<String> = getCustomDenylist()
    ): Result {
        val pkg = packageName?.trim().orEmpty()
        val act = activityName?.trim().orEmpty()
        val pkgLower = pkg.lowercase(Locale.ROOT)
        val normalizedDeny = denylist.mapNotNull(::normalizeEntry).toSet()
        val normalizedAllow = allowlist.mapNotNull(::normalizeEntry).toSet()

        if (pkgLower.isNotEmpty() && matchesAnyRule(pkgLower, normalizedDeny)) {
            val reasons = if (hasPasswordField) "custom_denylist, password_field" else "custom_denylist"
            return Result(
                sensitive = true,
                reason = reasons,
                matchedPackage = pkg,
                matchedActivity = "",
                hasPasswordField = hasPasswordField
            )
        }

        if (hasPasswordField) {
            val reasons = mutableListOf<String>()
            var matchedPkg = ""
            var matchedAct = ""
            if (pkgLower.isNotEmpty() && !matchesAnyRule(pkgLower, normalizedAllow) && isDefaultSensitivePackage(pkgLower)) {
                matchedPkg = pkg
                reasons.add("sensitive_package")
            }
            if (act.isNotEmpty() && !matchesAnyRule(pkgLower, normalizedAllow)) {
                val kw = findSensitiveActivityKeyword(act)
                if (kw != null) {
                    matchedAct = act
                    reasons.add("sensitive_activity:$kw")
                }
            }
            reasons.add("password_field")
            return Result(
                sensitive = true,
                reason = reasons.joinToString(", "),
                matchedPackage = matchedPkg,
                matchedActivity = matchedAct,
                hasPasswordField = true
            )
        }

        if (pkgLower.isNotEmpty() && matchesAnyRule(pkgLower, normalizedAllow)) {
            return Result(
                sensitive = false,
                reason = "",
                matchedPackage = "",
                matchedActivity = "",
                hasPasswordField = false
            )
        }

        val reasons = mutableListOf<String>()
        var matchedPkg = ""
        var matchedAct = ""

        if (pkgLower.isNotEmpty() && isDefaultSensitivePackage(pkgLower)) {
            matchedPkg = pkg
            reasons.add("sensitive_package")
        }

        if (act.isNotEmpty()) {
            val kw = findSensitiveActivityKeyword(act)
            if (kw != null) {
                matchedAct = act
                reasons.add("sensitive_activity:$kw")
            }
        }

        return if (reasons.isEmpty()) {
            Result(
                sensitive = false,
                reason = "",
                matchedPackage = "",
                matchedActivity = "",
                hasPasswordField = false
            )
        } else {
            Result(
                sensitive = true,
                reason = reasons.joinToString(", "),
                matchedPackage = matchedPkg,
                matchedActivity = matchedAct,
                hasPasswordField = false
            )
        }
    }

    fun isDefaultSensitivePackage(packageName: String?): Boolean {
        val pkg = normalizeEntry(packageName) ?: return false
        if (pkg in DEFAULT_SENSITIVE_PACKAGES) return true
        if (DEFAULT_SENSITIVE_PACKAGES.any { pkg.startsWith("$it.") }) return true
        return DEFAULT_SENSITIVE_PREFIXES.any { pkg.startsWith(it) }
    }

    fun findSensitiveActivityKeyword(activityName: String?): String? {
        val act = activityName?.trim().orEmpty()
        if (act.isEmpty()) return null

        val lower = act.lowercase(Locale.ROOT)
        for (kw in strongActivitySubstrings) {
            if (lower.contains(kw)) return kw
        }

        val tokens = tokenizeComponent(act)
        for (token in tokens) {
            if (token in exactActivityTokens) return token
            if (token.startsWith("pay") && token != "payload") return "pay"
            if (token.startsWith("lock")) return "lock"
            if (token.startsWith("auth") && !token.startsWith("author")) return "auth"
            if (token.startsWith("otp")) return "otp"
            if (safePinPrefixes.any { token.startsWith(it) }) return "pin"
        }
        return null
    }

    fun isSensitiveBlockedMessage(msg: String?): Boolean {
        return msg != null && msg.contains(BLOCKED_PREFIX)
    }

    /**
     * Converts a raw daemon/transport error containing SENSITIVE_SCREEN_BLOCKED into
     * concise, actionable guidance for MCP callers.
     */
    fun formatBlockedGuidance(raw: String): String {
        val trimmed = raw.trim()
        val reason = blockedReasonRegex.find(trimmed)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            .ifEmpty { "sensitive_screen" }
        val pkg = blockedPackageRegex.find(trimmed)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            .ifEmpty { "unknown" }

        return "$BLOCKED_PREFIX: $reason (pkg=$pkg). " +
            "Screenshots and blind input are paused to protect credentials and payment screens. " +
            "Use display_send_keys (BACK or HOME) to leave the screen, ask the user to complete " +
            "the sensitive step manually, or only retry with allow_sensitive=true (or disable " +
            "protect_sensitive via display_set_mode) after explicit user confirmation."
    }

    private fun normalizeEntry(entry: String?): String? {
        val normalized = entry?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return normalized.ifEmpty { null }
    }

    private fun matchesAnyRule(pkgLower: String, rules: Set<String>): Boolean {
        if (rules.isEmpty()) return false
        return rules.any { rule ->
            if (rule.endsWith(".")) {
                pkgLower.startsWith(rule)
            } else {
                pkgLower == rule || pkgLower.startsWith("$rule.")
            }
        }
    }

    private fun tokenizeComponent(text: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        val len = text.length
        for (i in 0 until len) {
            val c = text[i]
            if (!c.isLetterOrDigit()) {
                flushToken(tokens, current)
                continue
            }
            if (current.isNotEmpty() && c.isUpperCase()) {
                val prev = text[i - 1]
                val next = if (i + 1 < len) text[i + 1] else '\u0000'
                val boundaryAfterLowerOrDigit = prev.isLowerCase() || prev.isDigit()
                val acronymEnd = prev.isUpperCase() && next != '\u0000' && next.isLowerCase()
                if (boundaryAfterLowerOrDigit || acronymEnd) {
                    flushToken(tokens, current)
                }
            }
            current.append(c.lowercaseChar())
        }
        flushToken(tokens, current)
        return tokens
    }

    private fun flushToken(tokens: MutableList<String>, current: StringBuilder) {
        if (current.isNotEmpty()) {
            tokens.add(current.toString())
            current.setLength(0)
        }
    }
}
