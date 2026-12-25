package com.maifeipin.webmusic.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PkceHelperTest {

    @Test
    fun generateCodeVerifier_andChallenge_matchRfc7636() {
        val v1 = PkceHelper.generateCodeVerifier()
        val v2 = PkceHelper.generateCodeVerifier()

        assertTrue(v1.length in 43..128)
        assertNotEquals(v1, v2)
        assertTrue(v1.matches(Regex("^[A-Za-z0-9_-]+$")))

        val challenge = PkceHelper.computeCodeChallenge(v1)
        assertEquals(43, challenge.length)
        assertTrue(challenge.matches(Regex("^[A-Za-z0-9_-]{43}$")))

        // RFC 7636 Appendix B known vector
        val rfcVerifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val rfcChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        assertEquals(rfcChallenge, PkceHelper.computeCodeChallenge(rfcVerifier))
    }

    @Test
    fun constantTimeEquals_handlesMatchAndMismatch() {
        assertTrue(PkceHelper.constantTimeEquals("state-abc-123", "state-abc-123"))
        assertFalse(PkceHelper.constantTimeEquals("state-abc-123", "state-abc-124"))
        assertFalse(PkceHelper.constantTimeEquals("", ""))
        assertFalse(PkceHelper.constantTimeEquals(null, "abc"))
    }

    @Test
    fun isAllowedPublicHttpsOrigin_requiresHttpsAndHost() {
        assertTrue(PkceHelper.isAllowedPublicHttpsOrigin("https://music.maifeipin.com"))
        assertFalse(PkceHelper.isAllowedPublicHttpsOrigin("http://music.maifeipin.com"))
        assertFalse(PkceHelper.isAllowedPublicHttpsOrigin("http://100.115.42.126:5080"))
        assertFalse(PkceHelper.isAllowedPublicHttpsOrigin("javascript:alert(1)"))
        assertFalse(PkceHelper.isAllowedPublicHttpsOrigin(""))
    }

    @Test
    fun isMatchingRedirectUri_enforcesHostSchemeAndExactPath() {
        assertTrue(
            PkceHelper.isMatchingRedirectUri(
                "https://music.maifeipin.com/android/oauth2redirect?code=abc&state=xyz",
                "https://music.maifeipin.com"
            )
        )
        assertFalse(
            PkceHelper.isMatchingRedirectUri(
                "https://evil.example.com/android/oauth2redirect?code=abc&state=xyz",
                "https://music.maifeipin.com"
            )
        )
        assertFalse(
            PkceHelper.isMatchingRedirectUri(
                "http://music.maifeipin.com/android/oauth2redirect?code=abc&state=xyz",
                "https://music.maifeipin.com"
            )
        )
        assertFalse(
            PkceHelper.isMatchingRedirectUri(
                "https://music.maifeipin.com/other/path?code=abc&state=xyz",
                "https://music.maifeipin.com"
            )
        )
    }

    @Test
    fun isTrustedBearerTarget_requiresHttpsOrVerifiedPinnedTailscaleVpn() {
        val pinnedHost = "100.115.42.126"

        // HTTPS (public or Tailscale MagicDNS HTTPS) is always allowed regardless of VPN state
        assertTrue(PkceHelper.isTrustedBearerTarget("https", "music.maifeipin.com"))
        assertTrue(PkceHelper.isTrustedBearerTarget("https", "media.tailnet.ts.net"))

        // CGNAT HTTP WITHOUT verified active VPN route MUST be rejected (prevents carrier CGNAT cleartext leak!)
        assertFalse(
            PkceHelper.isTrustedBearerTarget(
                scheme = "http",
                host = pinnedHost,
                configuredIntranetHost = pinnedHost,
                isVpnRouteVerified = { false }
            )
        )

        // Unpinned arbitrary CGNAT IP even with VPN active MUST be rejected
        assertFalse(
            PkceHelper.isTrustedBearerTarget(
                scheme = "http",
                host = "100.64.0.99",
                configuredIntranetHost = pinnedHost,
                isVpnRouteVerified = { true }
            )
        )

        // Pinned Tailscale host WITH verified active VPN route IS allowed
        assertTrue(
            PkceHelper.isTrustedBearerTarget(
                scheme = "http",
                host = pinnedHost,
                configuredIntranetHost = pinnedHost,
                isVpnRouteVerified = { it == pinnedHost }
            )
        )

        // Plain LAN & public cleartext HTTP must NEVER receive admin Bearer tokens even if VPN is active
        assertFalse(PkceHelper.isTrustedBearerTarget("http", "192.168.1.100", "192.168.1.100") { true })
        assertFalse(PkceHelper.isTrustedBearerTarget("http", "10.0.0.5", "10.0.0.5") { true })
        assertFalse(PkceHelper.isTrustedBearerTarget("http", "172.16.0.2", "172.16.0.2") { true })
        assertFalse(PkceHelper.isTrustedBearerTarget("http", "music.maifeipin.com", "music.maifeipin.com") { true })

        // IPv4 CIDR route matcher
        assertTrue(PkceHelper.ipv4CidrContains("100.64.0.0", 10, "100.115.42.126"))
        assertTrue(PkceHelper.ipv4CidrContains("100.115.42.126", 32, "100.115.42.126"))
        assertTrue(PkceHelper.ipv4CidrContains("0.0.0.0", 0, "100.115.42.126"))
        assertFalse(PkceHelper.ipv4CidrContains("100.64.0.0", 10, "192.168.1.100"))
        assertFalse(PkceHelper.ipv4CidrContains("100.115.42.126", 32, "100.115.42.127"))

        assertTrue(PkceHelper.isTrustedIntranetUrl("http://100.115.42.126:5080"))
        assertTrue(PkceHelper.isTrustedIntranetUrl("https://media.tailnet.ts.net"))
        assertFalse(PkceHelper.isTrustedIntranetUrl("http://192.168.1.100:5080"))
    }

    @Test
    fun isIpv4RouteAllowedByLpm_respectsMoreSpecificExclusionRoutes() {
        val target = "100.115.42.126"

        // Broad unicast default route overridden by specific /32 RTN_THROW exclude -> MUST reject
        assertFalse(
            PkceHelper.isIpv4RouteAllowedByLpm(
                listOf(
                    Ipv4RouteEntry("0.0.0.0", 0, isUnicast = true),
                    Ipv4RouteEntry("100.115.42.126", 32, isUnicast = false)
                ),
                target
            )
        )

        // Tailscale 100.64.0.0/10 unicast overridden by /24 exclude -> MUST reject
        assertFalse(
            PkceHelper.isIpv4RouteAllowedByLpm(
                listOf(
                    Ipv4RouteEntry("100.64.0.0", 10, isUnicast = true),
                    Ipv4RouteEntry("100.115.42.0", 24, isUnicast = false)
                ),
                target
            )
        )

        // Equal-prefix conflict where one route is non-unicast exclude -> fail closed
        assertFalse(
            PkceHelper.isIpv4RouteAllowedByLpm(
                listOf(
                    Ipv4RouteEntry("100.64.0.0", 10, isUnicast = true),
                    Ipv4RouteEntry("100.64.0.0", 10, isUnicast = false)
                ),
                target
            )
        )

        // Broad exclude overridden by more specific /32 unicast -> allowed
        assertTrue(
            PkceHelper.isIpv4RouteAllowedByLpm(
                listOf(
                    Ipv4RouteEntry("100.64.0.0", 10, isUnicast = false),
                    Ipv4RouteEntry("100.115.42.126", 32, isUnicast = true)
                ),
                target
            )
        )

        // Clean Tailscale /10 unicast without exclusion -> allowed
        assertTrue(
            PkceHelper.isIpv4RouteAllowedByLpm(
                listOf(Ipv4RouteEntry("100.64.0.0", 10, isUnicast = true)),
                target
            )
        )

        // Unrelated route only -> rejected
        assertFalse(
            PkceHelper.isIpv4RouteAllowedByLpm(
                listOf(Ipv4RouteEntry("10.0.0.0", 8, isUnicast = true)),
                target
            )
        )
    }
}
