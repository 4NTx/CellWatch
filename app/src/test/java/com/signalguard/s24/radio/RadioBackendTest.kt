package com.signalguard.s24.radio

import com.signalguard.s24.domain.model.ActiveBackend
import com.signalguard.s24.domain.model.BackendMode
import com.signalguard.s24.platform.accessibility.QuickSettingsAccessibilityService
import com.signalguard.s24.platform.daemon.DaemonBinderProvider
import com.signalguard.s24.platform.daemon.RadioControlImpl
import com.signalguard.s24.platform.oem.OemDeviceHelper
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
        assertTrue(
            QuickSettingsAccessibilityService.matchesAnyLabel(
                QuickSettingsAccessibilityService.normalizeLabel("Modo de voo"),
                airplaneLabels
            )
        )
        assertTrue(
            QuickSettingsAccessibilityService.matchesAnyLabel(
                QuickSettingsAccessibilityService.normalizeLabel("Dados celulares, Desativado"),
                mobileLabels
            )
        )
        assertTrue(
            QuickSettingsAccessibilityService.matchesAnyLabel(
                QuickSettingsAccessibilityService.normalizeLabel("Mobile data, Disabled"),
                mobileLabels
            )
        )
        assertTrue(
            QuickSettingsAccessibilityService.matchesAnyLabel(
                QuickSettingsAccessibilityService.normalizeLabel("Mobile data, Enabled"),
                mobileLabels
            )
        )
        assertEquals(
            false,
            QuickSettingsAccessibilityService.inferCheckedStateFromDescription("mobile data, disabled")
        )
        assertEquals(
            true,
            QuickSettingsAccessibilityService.inferCheckedStateFromDescription("mobile data, enabled")
        )
    }

    @Test
    fun oemDeviceHelperIdentifiesXiaomiFamilyAndSamsung() {
        assertTrue(OemDeviceHelper.isXiaomiFamily(manufacturer = "Xiaomi", brand = "Xiaomi"))
        assertTrue(OemDeviceHelper.isXiaomiFamily(manufacturer = "Xiaomi", brand = "Redmi"))
        assertTrue(OemDeviceHelper.isXiaomiFamily(manufacturer = "  xiaomi ", brand = "POCO"))
        assertTrue(OemDeviceHelper.isXiaomiFamily(manufacturer = "Other", brand = "redmi"))
        assertTrue(OemDeviceHelper.isXiaomiFamily(manufacturer = "POCO", brand = "Other"))

        assertFalse(OemDeviceHelper.isXiaomiFamily(manufacturer = "samsung", brand = "samsung"))
        assertFalse(OemDeviceHelper.isXiaomiFamily(manufacturer = "Google", brand = "google"))
        assertFalse(OemDeviceHelper.isXiaomiFamily(manufacturer = "motorola", brand = "motorola"))
        assertFalse(OemDeviceHelper.isXiaomiFamily(manufacturer = null, brand = null))
        assertFalse(OemDeviceHelper.isXiaomiFamily(manufacturer = "", brand = ""))

        assertTrue(OemDeviceHelper.isSamsung("samsung"))
        assertTrue(OemDeviceHelper.isSamsung("  Samsung "))
        assertFalse(OemDeviceHelper.isSamsung("Xiaomi"))
        assertFalse(OemDeviceHelper.isSamsung(null))
    }

    @Test
    fun accessibilityPackageAllowlistSupportsHyperOsAndRejectsForeignApps() {
        val ownPkg = "com.signalguard.s24"
        assertTrue(QuickSettingsAccessibilityService.isAllowedQuickSettingsPackage("com.android.systemui", ownPkg))
        assertTrue(QuickSettingsAccessibilityService.isAllowedQuickSettingsPackage("com.android.settings", ownPkg))
        assertTrue(QuickSettingsAccessibilityService.isAllowedQuickSettingsPackage("miui.systemui.plugin", ownPkg))
        assertTrue(QuickSettingsAccessibilityService.isAllowedQuickSettingsPackage("com.miui.systemui", ownPkg))
        assertTrue(QuickSettingsAccessibilityService.isAllowedQuickSettingsPackage("", ownPkg))

        assertFalse(QuickSettingsAccessibilityService.isAllowedQuickSettingsPackage(ownPkg, ownPkg))
        assertFalse(QuickSettingsAccessibilityService.isAllowedQuickSettingsPackage("com.example.other", ownPkg))
    }

    @Test
    fun hiddenRadioMenuCommandsResolveForSamsungXiaomiAndAosp() {
        val samsung = RadioControlImpl.resolveHiddenRadioMenuCommands("samsung", "samsung")
        assertEquals(RadioControlImpl.SAMSUNG_BAND_MENU_START_CMD, samsung.primaryCmd)
        assertEquals(RadioControlImpl.SAMSUNG_BAND_SECRET_CODE_CMD, samsung.fallbackCmd)
        assertEquals("Band Selection (*#2263#)", samsung.displayLabel)

        val xiaomi = RadioControlImpl.resolveHiddenRadioMenuCommands("Xiaomi", "Redmi")
        assertEquals(RadioControlImpl.AOSP_RADIO_INFO_START_CMD, xiaomi.primaryCmd)
        assertEquals(RadioControlImpl.XIAOMI_TESTING_SETTINGS_CMD, xiaomi.fallbackCmd)
        assertEquals("Testing Menu (*#*#4636#*#*)", xiaomi.displayLabel)

        val poco = RadioControlImpl.resolveHiddenRadioMenuCommands("Xiaomi", "POCO")
        assertEquals(RadioControlImpl.XIAOMI_TESTING_SETTINGS_CMD, poco.fallbackCmd)

        val pixel = RadioControlImpl.resolveHiddenRadioMenuCommands("Google", "google")
        assertEquals(RadioControlImpl.AOSP_RADIO_INFO_START_CMD, pixel.primaryCmd)
        assertEquals(RadioControlImpl.AOSP_SETTINGS_RADIO_INFO_START_CMD, pixel.fallbackCmd)
        assertEquals("RadioInfo menu", pixel.displayLabel)
    }

    @Test
    fun mobileDataEnabledPrefersTelephonyManagerOverStaleGlobalSettings() {
        assertEquals(
            true,
            QuickSettingsAccessibilityService.resolveMobileDataEnabled(
                telephonyValue = true,
                perSubSetting = 0,
                globalSetting = 0
            )
        )
        assertEquals(
            false,
            QuickSettingsAccessibilityService.resolveMobileDataEnabled(
                telephonyValue = false,
                perSubSetting = 1,
                globalSetting = 1
            )
        )
        assertEquals(
            true,
            QuickSettingsAccessibilityService.resolveMobileDataEnabled(
                telephonyValue = null,
                perSubSetting = 1,
                globalSetting = 0
            )
        )
        assertEquals(
            false,
            QuickSettingsAccessibilityService.resolveMobileDataEnabled(
                telephonyValue = null,
                perSubSetting = -1,
                globalSetting = 0
            )
        )
        assertNull(
            QuickSettingsAccessibilityService.resolveMobileDataEnabled(
                telephonyValue = null,
                perSubSetting = -1,
                globalSetting = -1
            )
        )

        assertTrue("desligar" in QuickSettingsAccessibilityService.POSITIVE_DIALOG_LABELS)
        assertTrue("ligar" in QuickSettingsAccessibilityService.POSITIVE_DIALOG_LABELS)
        assertTrue("sim" in QuickSettingsAccessibilityService.POSITIVE_DIALOG_LABELS)
        assertTrue("yes" in QuickSettingsAccessibilityService.POSITIVE_DIALOG_LABELS)
    }
}
