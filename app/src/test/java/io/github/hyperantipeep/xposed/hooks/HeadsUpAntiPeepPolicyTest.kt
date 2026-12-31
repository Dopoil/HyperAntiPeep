package io.github.hyperantipeep.xposed.hooks

import io.github.hyperantipeep.config.AppFilterMode
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.xposed.engine.AntiPeepProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadsUpAntiPeepPolicyTest {

    @Test
    fun featureFlagOverrideRespectsMasterHeadsUpAndKey() {
        val defaultCfg = ConfigSnapshot()
        assertTrue(
            FeatureFlagHooks.shouldOverrideFeatureFlag(
                FeatureFlagHooks.FEATURE_MULTIPLE_FACES_AON,
                defaultCfg,
                allowWhenHeadsUpOff = false,
            )
        )
        assertFalse(
            FeatureFlagHooks.shouldOverrideFeatureFlag(
                "support_owner_faces_aon",
                defaultCfg,
                allowWhenHeadsUpOff = true,
            )
        )
        assertFalse(
            FeatureFlagHooks.shouldOverrideFeatureFlag(
                FeatureFlagHooks.FEATURE_MULTIPLE_FACES_AON,
                defaultCfg.copy(masterEnabled = false),
                allowWhenHeadsUpOff = true,
            )
        )
        assertTrue(
            FeatureFlagHooks.shouldOverrideFeatureFlag(
                FeatureFlagHooks.FEATURE_MULTIPLE_FACES_AON,
                defaultCfg.copy(headsUpEnabled = false),
                allowWhenHeadsUpOff = true,
            )
        )
        assertFalse(
            FeatureFlagHooks.shouldOverrideFeatureFlag(
                FeatureFlagHooks.FEATURE_MULTIPLE_FACES_AON,
                defaultCfg.copy(headsUpEnabled = false),
                allowWhenHeadsUpOff = false,
            )
        )
    }

    @Test
    fun headsUpProtectionActiveRespectsMasterAndHeadsUpToggles() {
        assertTrue(HeadsUpAntiPeepPolicy.isHeadsUpProtectionActive(ConfigSnapshot()))
        assertFalse(HeadsUpAntiPeepPolicy.isHeadsUpProtectionActive(ConfigSnapshot(masterEnabled = false)))
        assertFalse(HeadsUpAntiPeepPolicy.isHeadsUpProtectionActive(ConfigSnapshot(headsUpEnabled = false)))
        assertFalse(
            HeadsUpAntiPeepPolicy.isHeadsUpProtectionActive(
                ConfigSnapshot(masterEnabled = false, headsUpEnabled = false)
            )
        )
    }

    @Test
    fun entryEligibilityEnforcesAppFilterNativeSwitchKeyguardFocusAndProgress() {
        val cfg = ConfigSnapshot(
            masterEnabled = true,
            headsUpEnabled = true,
            appFilterMode = AppFilterMode.ONLY_SELECTED,
            filteredPackages = setOf("com.tencent.mm"),
        )

        // Eligible when package matches, unlocked, non-focus, no progress, native setting on or unset
        assertTrue(
            HeadsUpAntiPeepPolicy.isEntryEligible(
                config = cfg,
                packageName = "com.tencent.mm",
                isKeyguardShowing = false,
                isFocusNotification = false,
                hasProgressBar = false,
                nativeSettingValue = 1,
            )
        )
        assertTrue(
            HeadsUpAntiPeepPolicy.isEntryEligible(
                config = cfg,
                packageName = "com.tencent.mm",
                isKeyguardShowing = false,
                isFocusNotification = false,
                hasProgressBar = false,
                nativeSettingValue = -1,
            )
        )

        // Blocked when explicitly turned off in HyperOS native Settings
        assertFalse(
            HeadsUpAntiPeepPolicy.isEntryEligible(
                config = cfg,
                packageName = "com.tencent.mm",
                isKeyguardShowing = false,
                isFocusNotification = false,
                hasProgressBar = false,
                nativeSettingValue = 0,
            )
        )

        // Blocked for unlisted package, keyguard, focus notification, or progress bar
        assertFalse(HeadsUpAntiPeepPolicy.isEntryEligible(cfg, "com.android.settings", false, false, false, 1))
        assertFalse(HeadsUpAntiPeepPolicy.isEntryEligible(cfg, "com.tencent.mm", true, false, false, 1))
        assertFalse(HeadsUpAntiPeepPolicy.isEntryEligible(cfg, "com.tencent.mm", false, true, false, 1))
        assertFalse(HeadsUpAntiPeepPolicy.isEntryEligible(cfg, "com.tencent.mm", false, false, true, 1))
    }

    @Test
    fun syntheticAonPayloadAndVerdictMappingMatchHyperOsProtocol() {
        assertFalse(HeadsUpAntiPeepPolicy.verdictToShouldHide(AntiPeepProtocol.VERDICT_OWNER_ALONE))
        assertTrue(HeadsUpAntiPeepPolicy.verdictToShouldHide(AntiPeepProtocol.VERDICT_NOT_OWNER))
        assertTrue(HeadsUpAntiPeepPolicy.verdictToShouldHide(AntiPeepProtocol.VERDICT_MULTI_FACE))

        val hidePayload = HeadsUpAntiPeepPolicy.buildSyntheticAonResult(shouldHide = true)
        assertEquals(HeadsUpAntiPeepPolicy.AON_RESULT_ARRAY_LEN, hidePayload.size)
        val hideVal = hidePayload[HeadsUpAntiPeepPolicy.AON_RESULT_FACE_COUNT_INDEX]
        // HyperOS 3/4 algoType == 1 (multi-face): shouldHide = val > 1
        assertTrue(hideVal > 1)
        // HyperOS 4 algoType == 3 (owner-face, e.g. Xiaomi 15): shouldHide = val != 1
        assertTrue(hideVal != 1)

        val revealPayload = HeadsUpAntiPeepPolicy.buildSyntheticAonResult(shouldHide = false)
        assertEquals(HeadsUpAntiPeepPolicy.AON_RESULT_ARRAY_LEN, revealPayload.size)
        val revealVal = revealPayload[HeadsUpAntiPeepPolicy.AON_RESULT_FACE_COUNT_INDEX]
        assertFalse(revealVal > 1)
        assertEquals(1, revealVal)
    }

    private object FakeMiuiConfigs {
        @JvmField
        val ALREADY_TRUE_FINAL: Boolean = true

        @JvmField
        var MUTABLE_FLAG: Boolean = false
    }

    @Test
    fun syncBooleanFieldSkipsWriteWhenStaticFinalAlreadyMatchesTarget() {
        val finalField = FakeMiuiConfigs::class.java.getDeclaredField("ALREADY_TRUE_FINAL")
        assertTrue(FeatureFlagHooks.syncBooleanField(finalField, true))

        val mutableField = FakeMiuiConfigs::class.java.getDeclaredField("MUTABLE_FLAG")
        assertTrue(FeatureFlagHooks.syncBooleanField(mutableField, true))
        assertTrue(FakeMiuiConfigs.MUTABLE_FLAG)
        assertTrue(FeatureFlagHooks.syncBooleanField(mutableField, false))
        assertFalse(FakeMiuiConfigs.MUTABLE_FLAG)
    }

    @Test
    fun pendingBindGuardPreventsPrematureTeardownAndStaleUnbindAcrossTtlWindow() {
        // Defer teardown whenever either visible banners OR in-flight async binds remain
        assertFalse(HeadsUpAntiPeepPolicy.shouldDeferTeardown(activeEntryCount = 0, activePendingBindCount = 0))
        assertTrue(HeadsUpAntiPeepPolicy.shouldDeferTeardown(activeEntryCount = 1, activePendingBindCount = 0))
        assertTrue(HeadsUpAntiPeepPolicy.shouldDeferTeardown(activeEntryCount = 0, activePendingBindCount = 1))
        assertTrue(HeadsUpAntiPeepPolicy.shouldDeferTeardown(activeEntryCount = 1, activePendingBindCount = 2))

        val key = "0|com.tencent.mobileqq|517|null|10270"
        val startMs = 50_000L
        // Active bind within TTL suppresses stale unbindHeadsUpView from previous banner dismissal
        assertTrue(
            HeadsUpAntiPeepPolicy.shouldSuppressStaleUnbind(
                entryKey = key,
                pendingBindStartedAtMs = startMs,
                nowMs = startMs + 120L,
            )
        )
        assertTrue(
            HeadsUpAntiPeepPolicy.shouldSuppressStaleUnbind(
                entryKey = key,
                pendingBindStartedAtMs = startMs,
                nowMs = startMs + HeadsUpAntiPeepPolicy.PENDING_BIND_TTL_MS,
            )
        )
        // Expired or missing pending bind allows normal unbindHeadsUpView cleanup
        assertFalse(
            HeadsUpAntiPeepPolicy.shouldSuppressStaleUnbind(
                entryKey = key,
                pendingBindStartedAtMs = startMs,
                nowMs = startMs + HeadsUpAntiPeepPolicy.PENDING_BIND_TTL_MS + 1L,
            )
        )
        assertFalse(
            HeadsUpAntiPeepPolicy.shouldSuppressStaleUnbind(
                entryKey = key,
                pendingBindStartedAtMs = null,
                nowMs = startMs + 100L,
            )
        )
        assertFalse(
            HeadsUpAntiPeepPolicy.shouldSuppressStaleUnbind(
                entryKey = "",
                pendingBindStartedAtMs = startMs,
                nowMs = startMs + 100L,
            )
        )
    }
}
