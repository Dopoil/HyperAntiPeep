package io.github.hyperantipeep.xposed.hooks

import io.github.hyperantipeep.config.AppFilterMode
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.DetectionBackendMode
import io.github.hyperantipeep.xposed.engine.AntiPeepProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadsUpAntiPeepPolicyTest {

    @Test
    fun featureFlagOverrideRespectsMasterBackendAndKey() {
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
        assertFalse(
            FeatureFlagHooks.shouldOverrideFeatureFlag(
                FeatureFlagHooks.FEATURE_MULTIPLE_FACES_AON,
                defaultCfg.copy(backendMode = DetectionBackendMode.NATIVE_AON_ONLY),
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
    fun backendResolutionHandlesAutoForce2dAndNativeOnly() {
        val autoCfg = ConfigSnapshot(backendMode = DetectionBackendMode.AUTO)
        assertEquals(
            BackendDecision.USE_CUSTOM_ENGINE,
            HeadsUpAntiPeepPolicy.resolveBackend(autoCfg, AntiPeepProtocol.HW_STATE_NATIVE_AON_ABSENT),
        )
        assertEquals(
            BackendDecision.USE_CUSTOM_ENGINE,
            HeadsUpAntiPeepPolicy.resolveBackend(autoCfg, AntiPeepProtocol.HW_STATE_UNKNOWN),
        )
        assertEquals(
            BackendDecision.USE_NATIVE_AON,
            HeadsUpAntiPeepPolicy.resolveBackend(autoCfg, AntiPeepProtocol.HW_STATE_NATIVE_AON_PRESENT),
        )

        val force2d = ConfigSnapshot(backendMode = DetectionBackendMode.FORCE_2D_FACE)
        assertEquals(
            BackendDecision.USE_CUSTOM_ENGINE,
            HeadsUpAntiPeepPolicy.resolveBackend(force2d, AntiPeepProtocol.HW_STATE_NATIVE_AON_PRESENT),
        )
        // Default configuration uses unified 2D face engine even on native-AON flagships
        assertEquals(
            BackendDecision.USE_CUSTOM_ENGINE,
            HeadsUpAntiPeepPolicy.resolveBackend(ConfigSnapshot(), AntiPeepProtocol.HW_STATE_NATIVE_AON_PRESENT),
        )

        val nativeOnly = ConfigSnapshot(backendMode = DetectionBackendMode.NATIVE_AON_ONLY)
        assertEquals(
            BackendDecision.USE_NATIVE_AON,
            HeadsUpAntiPeepPolicy.resolveBackend(nativeOnly, AntiPeepProtocol.HW_STATE_NATIVE_AON_ABSENT),
        )

        val disabled = ConfigSnapshot(masterEnabled = false)
        assertEquals(
            BackendDecision.DISABLED,
            HeadsUpAntiPeepPolicy.resolveBackend(disabled, AntiPeepProtocol.HW_STATE_NATIVE_AON_ABSENT),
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
}
