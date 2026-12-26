package com.signalguard.s24.radio

import com.signalguard.s24.domain.model.ActiveBackend
import com.signalguard.s24.domain.model.BackendMode
import com.signalguard.s24.platform.accessibility.QuickSettingsAccessibilityService
import com.signalguard.s24.platform.daemon.DaemonBinderProvider
import com.signalguard.s24.platform.daemon.RadioControlImpl
import com.signalguard.s24.platform.radio.BackendAvailability
import com.signalguard.s24.platform.radio.BackendSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioBackendTest {

    @Test
    fun autoModeRespectsZeroRootZeroShizukuPriority() {
        assertEquals(
            ActiveBackend.SELF_DAEMON,
            BackendSelector.resolve(BackendMode.AUTO, BackendAvailability(selfDaemonAlive = true, accessibilityEnabled = true))
        )
        assertEquals(
            ActiveBackend.ACCESSIBILITY,
            BackendSelector.resolve(BackendMode.AUTO, BackendAvailability(selfDaemonAlive = false, accessibilityEnabled = true))
        )
        assertEquals(
            ActiveBackend.ASSISTANT_ONLY,
            BackendSelector.resolve(BackendMode.AUTO, BackendAvailability(selfDaemonAlive = false, accessibilityEnabled = false))
        )
    }

    @Test
    fun explicitBackendModesFallBackOnlyToAssistantOnly() {
        val none = BackendAvailability(selfDaemonAlive = false, accessibilityEnabled = false)
        assertEquals(ActiveBackend.ASSISTANT_ONLY, BackendSelector.resolve(BackendMode.SELF_DAEMON, none))
        assertEquals(ActiveBackend.ASSISTANT_ONLY, BackendSelector.resolve(BackendMode.ACCESSIBILITY, none))
        assertEquals(ActiveBackend.ASSISTANT_ONLY, BackendSelector.resolve(BackendMode.ASSISTANT_ONLY, BackendAvailability(true, true)))
        assertEquals(ActiveBackend.ACCESSIBILITY, BackendSelector.resolve(BackendMode.ACCESSIBILITY, BackendAvailability(true, true)))
        assertEquals(ActiveBackend.SELF_DAEMON, BackendSelector.resolve(BackendMode.SELF_DAEMON, BackendAvailability(true, false)))
    }

    @Test
    fun privateDnsMessageAndSummaryMatchContract() {
        assertEquals(
            "Automatic Private DNS requires the ADB Daemon backend.",
            BackendSelector.PRIVATE_DNS_REQUIRES_PRIVILEGED_MSG
        )
        assertTrue(BackendSelector.formatStatusSummary(ActiveBackend.SELF_DAEMON).contains("ADB Daemon"))
        assertTrue(BackendSelector.formatStatusSummary(ActiveBackend.ACCESSIBILITY).contains("Accessibility"))
        assertTrue(BackendSelector.formatStatusSummary(ActiveBackend.ASSISTANT_ONLY).contains("Manual"))

        for (backend in ActiveBackend.entries) {
            val summary = BackendSelector.formatStatusSummary(backend).lowercase()
            assertFalse(summary.contains("root"))
            assertFalse(summary.contains("magisk"))
            assertFalse(summary.contains("kernelsu"))
            assertFalse(summary.contains("apatch"))
            assertFalse(summary.contains("shizuku"))
        }
    }

    @Test
    fun sanitizePrivateDnsModeAcceptsOnlyAllowedValues() {
        assertEquals("off", RadioControlImpl.sanitizePrivateDnsMode("off"))
        assertEquals("off", RadioControlImpl.sanitizePrivateDnsMode("  OFF "))
        assertEquals("opportunistic", RadioControlImpl.sanitizePrivateDnsMode("opportunistic"))
        assertEquals("hostname", RadioControlImpl.sanitizePrivateDnsMode("Hostname"))

        assertNull(RadioControlImpl.sanitizePrivateDnsMode(null))
        assertNull(RadioControlImpl.sanitizePrivateDnsMode(""))
        assertNull(RadioControlImpl.sanitizePrivateDnsMode("strict"))
        assertNull(RadioControlImpl.sanitizePrivateDnsMode("off; rm -rf /"))
        assertNull(RadioControlImpl.sanitizePrivateDnsMode("hostname\nreboot"))
    }

    @Test
    fun sanitizePrivateDnsSpecifierBlocksShellInjectionAndMalformedHostnames() {
        assertEquals(
            "1dot1dot1dot1.cloudflare-dns.com",
            RadioControlImpl.sanitizePrivateDnsSpecifier("1dot1dot1dot1.cloudflare-dns.com")
        )
        assertEquals("dns.google", RadioControlImpl.sanitizePrivateDnsSpecifier("  dns.google  "))
        assertEquals("dns.quad9.net", RadioControlImpl.sanitizePrivateDnsSpecifier("dns.quad9.net"))

        val invalidHosts = listOf(
            null,
            "",
            "   ",
            "1dot1dot1dot1.cloudflare-dns.com; reboot",
            "dns.google && id",
            "dns.google | cat /etc/passwd",
            "\$(whoami).dns.google",
            "`id`.dns.google",
            "dns.google\nreboot",
            "dns google",
            ".dns.google",
            "dns.google.",
            "-dns.google",
            "dns.google-",
            "dns..google",
            "a".repeat(64) + ".com",
            "a.".repeat(130) + "com"
        )
        for (candidate in invalidHosts) {
            assertNull("Expected rejection for: $candidate", RadioControlImpl.sanitizePrivateDnsSpecifier(candidate))
        }
    }

    @Test
    fun daemonProviderUidAllowlistAcceptsOnlyRootShellOrOwnUid() {
        val ownUid = 10299
        assertTrue(DaemonBinderProvider.isAuthorizedUid(0, ownUid))
        assertTrue(DaemonBinderProvider.isAuthorizedUid(2000, ownUid))
        assertTrue(DaemonBinderProvider.isAuthorizedUid(ownUid, ownUid))
        assertFalse(DaemonBinderProvider.isAuthorizedUid(1000, ownUid))
        assertFalse(DaemonBinderProvider.isAuthorizedUid(10298, ownUid))
        assertFalse(DaemonBinderProvider.isAuthorizedUid(-1, ownUid))
    }

    @Test
    fun accessibilityLabelNormalizationHandlesMultilingualQuickSettings() {
        val mobileLabels = QuickSettingsAccessibilityService.MOBILE_DATA_LABELS
        val airplaneLabels = QuickSettingsAccessibilityService.AIRPLANE_LABELS

        assertEquals("dados moveis", QuickSettingsAccessibilityService.normalizeLabel("Dados moveis"))
        assertEquals("modo aviao", QuickSettingsAccessibilityService.normalizeLabel("  Modo Aviao  "))

        assertTrue(QuickSettingsAccessibilityService.matchesAnyLabel(QuickSettingsAccessibilityService.normalizeLabel("Mobile data, Off"), mobileLabels))
        assertTrue(QuickSettingsAccessibilityService.matchesAnyLabel(QuickSettingsAccessibilityService.normalizeLabel("Internet"), mobileLabels))
        assertTrue(QuickSettingsAccessibilityService.matchesAnyLabel(QuickSettingsAccessibilityService.normalizeLabel("Dados móveis, Ativado"), mobileLabels))
        assertTrue(QuickSettingsAccessibilityService.matchesAnyLabel(QuickSettingsAccessibilityService.normalizeLabel("Datos móviles"), mobileLabels))
        assertTrue(QuickSettingsAccessibilityService.matchesAnyLabel(QuickSettingsAccessibilityService.normalizeLabel("Mobile Daten"), mobileLabels))
        assertTrue(QuickSettingsAccessibilityService.matchesAnyLabel(QuickSettingsAccessibilityService.normalizeLabel("Données mobiles"), mobileLabels))
        assertFalse(QuickSettingsAccessibilityService.matchesAnyLabel(QuickSettingsAccessibilityService.normalizeLabel("Wi-Fi"), mobileLabels))

        assertTrue(QuickSettingsAccessibilityService.matchesAnyLabel(QuickSettingsAccessibilityService.normalizeLabel("Airplane mode, On"), airplaneLabels))
        assertTrue(QuickSettingsAccessibilityService.matchesAnyLabel(QuickSettingsAccessibilityService.normalizeLabel("Flight mode"), airplaneLabels))
        assertTrue(QuickSettingsAccessibilityService.matchesAnyLabel(QuickSettingsAccessibilityService.normalizeLabel("Modo avião, Desativado"), airplaneLabels))
        assertTrue(QuickSettingsAccessibilityService.matchesAnyLabel(QuickSettingsAccessibilityService.normalizeLabel("Flugmodus"), airplaneLabels))
        assertTrue(QuickSettingsAccessibilityService.matchesAnyLabel(QuickSettingsAccessibilityService.normalizeLabel("Mode avion"), airplaneLabels))

        assertFalse(
            QuickSettingsAccessibilityService.matchesAnyLabel(
                QuickSettingsAccessibilityService.normalizeLabel("Mobile data disabled"),
                mobileLabels
            )
        )
        assertTrue(
            QuickSettingsAccessibilityService.matchesTileLabel(
                QuickSettingsAccessibilityService.normalizeLabel("Mobile data SIM 1"),
                mobileLabels,
                hasTileHint = true
            )
        )
    }
}
