package com.meowvd.studio.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class CfTokenValidatorTest {

    @Test
    fun validatesCleanAndCliPrefixedTokens() {
        val rawJson = """{"a":"acct1234567890","t":"11111111-2222-3333-4444-555555555555","s":"c2VjcmV0"}"""
        val b64 = Base64.getEncoder().encodeToString(rawJson.toByteArray(StandardCharsets.UTF_8))

        val res1 = CfTokenValidator.validate(b64)
        assertTrue(res1 is TokenValidationResult.Valid)
        val v1 = res1 as TokenValidationResult.Valid
        assertEquals(b64, v1.cleanToken)
        assertEquals("11111111…", v1.shortTunnelId)

        val cli = "cloudflared service install --token \"$b64\""
        val res2 = CfTokenValidator.validate(cli)
        assertTrue(res2 is TokenValidationResult.Valid)
        assertEquals(b64, (res2 as TokenValidationResult.Valid).cleanToken)
    }

    @Test
    fun rejectsMalformedOrIncompleteTokens() {
        assertTrue(CfTokenValidator.validate("") is TokenValidationResult.Invalid)
        assertTrue(CfTokenValidator.validate("not-valid-base64!!!") is TokenValidationResult.Invalid)

        val missingSecret = Base64.getEncoder().encodeToString("""{"a":"acct","t":"tid"}""".toByteArray())
        assertTrue(CfTokenValidator.validate(missingSecret) is TokenValidationResult.Invalid)
    }

    @Test
    fun sanitizesBoundDomainsCleanly() {
        assertEquals("vd.example.com", CfTokenValidator.sanitizeDomain("https://VD.Example.com/mcp "))
        assertEquals("mcp.local.dev", CfTokenValidator.sanitizeDomain("http://mcp.local.dev/"))
    }
}
