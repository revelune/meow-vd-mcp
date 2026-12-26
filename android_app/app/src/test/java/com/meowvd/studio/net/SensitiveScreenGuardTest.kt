package com.meowvd.studio.net

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SensitiveScreenGuardTest {

    @After
    fun tearDown() {
        SensitiveScreenGuard.resetCustomRules()
    }

    @Test
    fun detectsPaymentBankingAndWalletPackages() {
        val blockedPackages = listOf(
            "com.eg.android.AlipayGphone",
            "com.alipay.mobile.quinox",
            "com.google.android.apps.walletnfcrel",
            "com.unionpay",
            "com.paypal.android.p2pmobile",
            "com.icbc",
            "cmb.pb",
            "com.chase.sig.android",
            "com.revolut.revolut",
            "com.binance.dev"
        )
        for (pkg in blockedPackages) {
            val res = SensitiveScreenGuard.check(pkg, "$pkg.MainActivity", false)
            assertTrue("Expected blocked for $pkg", res.sensitive)
            assertEquals(pkg, res.matchedPackage)
            assertTrue(res.reason.contains("sensitive_package"))
        }
    }

    @Test
    fun detectsPasswordManagersAndKeyguardScreens() {
        val bitwarden = SensitiveScreenGuard.check("com.x8bit.bitwarden", "com.x8bit.bitwarden.MainActivity")
        assertTrue(bitwarden.sensitive)
        assertTrue(bitwarden.reason.contains("sensitive_package"))

        val onePass = SensitiveScreenGuard.check("com.onepassword.android", "com.onepassword.android.VaultActivity")
        assertTrue(onePass.sensitive)

        val keePass = SensitiveScreenGuard.check("keepass2android.keepass2android", "keepass2android.EntryActivity")
        assertTrue(keePass.sensitive)

        val keyguardPkg = SensitiveScreenGuard.check("com.android.keyguard", "com.android.keyguard.Main")
        assertTrue(keyguardPkg.sensitive)

        val systemUiKeyguard = SensitiveScreenGuard.check(
            "com.android.systemui",
            "com.android.systemui.keyguard.KeyguardViewMediator"
        )
        assertTrue(systemUiKeyguard.sensitive)
        assertTrue(systemUiKeyguard.reason.contains("keyguard"))

        val credentialConfirm = SensitiveScreenGuard.check(
            "com.android.settings",
            "com.android.settings.password.ConfirmDeviceCredentialActivity"
        )
        assertTrue(credentialConfirm.sensitive)
        assertTrue(credentialConfirm.reason.contains("password"))

        val biometric = SensitiveScreenGuard.check(
            "com.android.systemui",
            "com.android.systemui.biometrics.AuthContainerView"
        )
        assertTrue(biometric.sensitive)
        assertTrue(biometric.reason.contains("biometric"))
    }

    @Test
    fun handlesWeChatPayViaActivityWhileKeepingNormalChatAllowed() {
        val chat = SensitiveScreenGuard.check("com.tencent.mm", "com.tencent.mm.ui.LauncherUI")
        assertFalse(chat.sensitive)

        val wallet = SensitiveScreenGuard.check(
            "com.tencent.mm",
            "com.tencent.mm.plugin.wallet.balance.ui.WalletBalanceManagerUI"
        )
        assertTrue(wallet.sensitive)
        assertTrue(wallet.reason.contains("wallet"))

        val remit = SensitiveScreenGuard.check(
            "com.tencent.mm",
            "com.tencent.mm.plugin.remittance.ui.RemittanceUI"
        )
        assertTrue(remit.sensitive)
        assertTrue(remit.reason.contains("remittance"))
    }

    @Test
    fun detectsActivityKeywordsWithoutCommonFalsePositives() {
        val sensitiveActivities = listOf(
            "com.example.shop.PayActivity",
            "com.example.shop.CashierActivity",
            "com.example.shop.VerifyOtpActivity",
            "com.example.shop.PinInputActivity",
            "com.example.shop.payscreen",
            "com.example.shop.banklogin",
            "com.example.app.AppLockActivity"
        )
        for (act in sensitiveActivities) {
            val res = SensitiveScreenGuard.check("com.example.app", act)
            assertTrue("Expected sensitive for $act", res.sensitive)
            assertEquals(act, res.matchedActivity)
            assertTrue(res.reason.contains("sensitive_activity:"))
        }

        val safeActivities = listOf(
            "com.android.deskclock.DeskClock",
            "com.example.app.DisplayActivity",
            "com.example.app.SpinnerDemoActivity",
            "com.example.app.ShoppingCartActivity",
            "com.example.app.AuthorProfileActivity",
            "com.example.app.HotspotSettings",
            "com.example.app.BlockListActivity",
            "com.example.app.PayloadActivity",
            "com.example.app.PinchZoomActivity"
        )
        for (act in safeActivities) {
            val res = SensitiveScreenGuard.check("com.example.app", act)
            assertFalse("Expected safe for $act but got ${res.reason}", res.sensitive)
        }
    }

    @Test
    fun passwordFieldAlwaysBlocksEvenWhenAllowlisted() {
        SensitiveScreenGuard.setCustomAllowlist(listOf("com.example.trusted"))
        val safeWithoutPw = SensitiveScreenGuard.check("com.example.trusted", "com.example.trusted.PayActivity", false)
        assertFalse(safeWithoutPw.sensitive)

        val blockedWithPw = SensitiveScreenGuard.check("com.example.trusted", "com.example.trusted.LoginActivity", true)
        assertTrue(blockedWithPw.sensitive)
        assertTrue(blockedWithPw.hasPasswordField)
        assertEquals("password_field", blockedWithPw.reason)
    }

    @Test
    fun customDenylistAndAllowlistOverridesWorkWithFailClosedPrecedence() {
        val neutralBefore = SensitiveScreenGuard.check("com.example.secretapp", "com.example.secretapp.MainActivity")
        assertFalse(neutralBefore.sensitive)

        SensitiveScreenGuard.addDeniedPackage("com.example.secretapp")
        val denied = SensitiveScreenGuard.check("com.example.secretapp", "com.example.secretapp.MainActivity")
        assertTrue(denied.sensitive)
        assertEquals("custom_denylist", denied.reason)
        assertEquals("com.example.secretapp", denied.matchedPackage)

        // Denylist wins over allowlist (fail-closed)
        SensitiveScreenGuard.addAllowedPackage("com.example.secretapp")
        val conflict = SensitiveScreenGuard.check("com.example.secretapp", "com.example.secretapp.MainActivity")
        assertTrue(conflict.sensitive)
        assertEquals("custom_denylist", conflict.reason)

        // Allowlist overrides default package/activity heuristics
        SensitiveScreenGuard.setCustomAllowlist(listOf("com.x8bit.bitwarden"))
        val allowed = SensitiveScreenGuard.check("com.x8bit.bitwarden", "com.x8bit.bitwarden.MainActivity")
        assertFalse(allowed.sensitive)

        // Reset restores defaults
        SensitiveScreenGuard.resetCustomRules()
        val restored = SensitiveScreenGuard.check("com.x8bit.bitwarden", "com.x8bit.bitwarden.MainActivity")
        assertTrue(restored.sensitive)

        // Per-call parameter overrides do not mutate global rules
        val perCallAllow = SensitiveScreenGuard.check(
            "com.eg.android.AlipayGphone",
            "com.eg.android.AlipayGphone.AlipayLogin",
            hasPasswordField = false,
            allowlist = setOf("com.eg.android.AlipayGphone"),
            denylist = emptySet()
        )
        assertFalse(perCallAllow.sensitive)
        assertTrue(SensitiveScreenGuard.getCustomAllowlist().isEmpty())
    }

    @Test
    fun handlesNullAndBlankInputsSafely() {
        val res = SensitiveScreenGuard.check(null, "   ", false)
        assertFalse(res.sensitive)
        assertEquals("", res.reason)
        assertEquals("", res.matchedPackage)
        assertEquals("", res.matchedActivity)
        assertFalse(res.hasPasswordField)
    }

    @Test
    fun parsesBlockedErrorMessagesAndFormatsGuidance() {
        assertFalse(SensitiveScreenGuard.isSensitiveBlockedMessage(null))
        assertFalse(SensitiveScreenGuard.isSensitiveBlockedMessage(""))
        assertFalse(SensitiveScreenGuard.isSensitiveBlockedMessage("IOException: socket closed"))

        val plain = "SENSITIVE_SCREEN_BLOCKED: sensitive_package (pkg=com.x8bit.bitwarden)"
        val wrapped = "SecurityException: SENSITIVE_SCREEN_BLOCKED: password_field (pkg=com.example.shop)"

        assertTrue(SensitiveScreenGuard.isSensitiveBlockedMessage(plain))
        assertTrue(SensitiveScreenGuard.isSensitiveBlockedMessage(wrapped))

        val guidancePlain = SensitiveScreenGuard.formatBlockedGuidance(plain)
        assertTrue(guidancePlain.contains("SENSITIVE_SCREEN_BLOCKED"))
        assertTrue(guidancePlain.contains("sensitive_package"))
        assertTrue(guidancePlain.contains("com.x8bit.bitwarden"))
        assertTrue(guidancePlain.contains("BACK"))
        assertTrue(guidancePlain.contains("HOME"))
        assertTrue(guidancePlain.contains("allow_sensitive"))
        assertTrue(guidancePlain.contains("protect_sensitive"))

        val guidanceWrapped = SensitiveScreenGuard.formatBlockedGuidance(wrapped)
        assertTrue(guidanceWrapped.contains("password_field"))
        assertTrue(guidanceWrapped.contains("com.example.shop"))

        val guidanceFallback = SensitiveScreenGuard.formatBlockedGuidance("SENSITIVE_SCREEN_BLOCKED")
        assertTrue(guidanceFallback.contains("sensitive_screen"))
        assertTrue(guidanceFallback.contains("unknown"))
    }
}
