package io.github.hyperantipeep.xposed.hooks

import io.github.hyperantipeep.xposed.engine.AntiPeepProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareAonProbePolicyTest {

    @Test
    fun xiaomi12sOs3WithoutAonResolvesAbsent() {
        val state = HardwareAonProbePolicy.resolveHardwareAonState(
            hasAonPackage = false,
            declaredHalCount = 0,
            directHalPresent = false,
            aonFacePropSupported = false,
            nativeHeadsUpAonFeatureEnabled = false,
        )
        assertEquals(AntiPeepProtocol.HW_STATE_NATIVE_AON_ABSENT, state)
    }

    @Test
    fun xiaomi15Os4WithRestrictedGetDeclaredInstancesResolvesPresentViaDirectHalOrProp() {
        // Case 1: direct checkService/isDeclared succeeds even when getDeclaredInstances throws (null)
        val viaDirectHal = HardwareAonProbePolicy.resolveHardwareAonState(
            hasAonPackage = true,
            declaredHalCount = null,
            directHalPresent = true,
            aonFacePropSupported = true,
            nativeHeadsUpAonFeatureEnabled = true,
        )
        assertEquals(AntiPeepProtocol.HW_STATE_NATIVE_AON_PRESENT, viaDirectHal)

        // Case 2: both getDeclaredInstances and direct checkService blocked by SELinux, ro.miui.support.aon.facev2=1 rescues
        val viaPropFallback = HardwareAonProbePolicy.resolveHardwareAonState(
            hasAonPackage = true,
            declaredHalCount = null,
            directHalPresent = false,
            aonFacePropSupported = true,
            nativeHeadsUpAonFeatureEnabled = true,
        )
        assertEquals(AntiPeepProtocol.HW_STATE_NATIVE_AON_PRESENT, viaPropFallback)
    }

    @Test
    fun hardwareAonDeviceWithStockNotificationFeatureDisabledResolvesAbsent() {
        // Prevents double-failure void in AUTO mode when a device has AON hardware for gestures
        // but Xiaomi disabled both support_multiple_faces_aon & support_owner_faces_aon in XML.
        val state = HardwareAonProbePolicy.resolveHardwareAonState(
            hasAonPackage = true,
            declaredHalCount = 1,
            directHalPresent = true,
            aonFacePropSupported = true,
            nativeHeadsUpAonFeatureEnabled = false,
        )
        assertEquals(AntiPeepProtocol.HW_STATE_NATIVE_AON_ABSENT, state)
    }

    @Test
    fun portedAonApkWithoutHardwareOrMissingAonPkgResolvesAbsent() {
        val apkOnlyNoHw = HardwareAonProbePolicy.resolveHardwareAonState(
            hasAonPackage = true,
            declaredHalCount = 0,
            directHalPresent = false,
            aonFacePropSupported = false,
            nativeHeadsUpAonFeatureEnabled = true,
        )
        assertEquals(AntiPeepProtocol.HW_STATE_NATIVE_AON_ABSENT, apkOnlyNoHw)

        val propWithoutPkg = HardwareAonProbePolicy.resolveHardwareAonState(
            hasAonPackage = false,
            declaredHalCount = null,
            directHalPresent = true,
            aonFacePropSupported = true,
            nativeHeadsUpAonFeatureEnabled = true,
        )
        assertEquals(AntiPeepProtocol.HW_STATE_NATIVE_AON_ABSENT, propWithoutPkg)

        // Explicit declaredHalCount == 0 + directHal == false must not be overridden by stale prop alone
        val explicitZeroHal = HardwareAonProbePolicy.resolveHardwareAonState(
            hasAonPackage = true,
            declaredHalCount = 0,
            directHalPresent = false,
            aonFacePropSupported = true,
            nativeHeadsUpAonFeatureEnabled = true,
        )
        assertEquals(AntiPeepProtocol.HW_STATE_NATIVE_AON_ABSENT, explicitZeroHal)
    }

    @Test
    fun futureOsWithoutFeatureParserFallsBackToHardwareSignals() {
        val present = HardwareAonProbePolicy.resolveHardwareAonState(
            hasAonPackage = true,
            declaredHalCount = null,
            directHalPresent = true,
            aonFacePropSupported = true,
            nativeHeadsUpAonFeatureEnabled = null,
        )
        assertEquals(AntiPeepProtocol.HW_STATE_NATIVE_AON_PRESENT, present)

        val absent = HardwareAonProbePolicy.resolveHardwareAonState(
            hasAonPackage = true,
            declaredHalCount = null,
            directHalPresent = false,
            aonFacePropSupported = false,
            nativeHeadsUpAonFeatureEnabled = null,
        )
        assertEquals(AntiPeepProtocol.HW_STATE_NATIVE_AON_ABSENT, absent)
    }

    @Test
    fun bridgeAccessPolicyEnforcesFourTierRoleMatrix() {
        val allOps = listOf(
            AntiPeepProtocol.OP_PING,
            AntiPeepProtocol.OP_HAS_ENROLLED_FACES,
            AntiPeepProtocol.OP_GET_HARDWARE_STATE,
            AntiPeepProtocol.OP_START_SESSION,
            AntiPeepProtocol.OP_CANCEL_SESSION,
            AntiPeepProtocol.OP_REGISTER_ENGINE_HOST,
            AntiPeepProtocol.OP_GET_DIAGNOSTIC_FACE_STATUS,
            AntiPeepProtocol.OP_SCAN_CONFLICT_MODULES,
        )

        // SYSTEM_UI_HOST (shared uid=1000 or dedicated-UID Android 17 SystemUI) may invoke every op
        for (op in allOps) {
            assertTrue(
                "SystemUI host should be allowed op=$op",
                BridgeAccessPolicy.isOperationAllowed(BridgeAccessPolicy.CallerRole.SYSTEM_UI_HOST, op),
            )
            assertFalse(
                "Unauthorized caller must be denied op=$op",
                BridgeAccessPolicy.isOperationAllowed(BridgeAccessPolicy.CallerRole.UNAUTHORIZED, op),
            )
        }

        // Other privileged scopes (InCallUI, NotificationCenter) may relay sessions/queries,
        // but MUST NOT register an engine host
        for (op in allOps) {
            val expected = op != AntiPeepProtocol.OP_REGISTER_ENGINE_HOST
            assertEquals(
                "Privileged scope op=$op expectation mismatch",
                expected,
                BridgeAccessPolicy.isOperationAllowed(BridgeAccessPolicy.CallerRole.PRIVILEGED_SCOPE, op),
            )
        }

        // Companion UI app is strictly limited to read-only diagnostic queries
        assertTrue(
            BridgeAccessPolicy.isOperationAllowed(
                BridgeAccessPolicy.CallerRole.DIAGNOSTIC_APP,
                AntiPeepProtocol.OP_PING,
            ),
        )
        assertTrue(
            BridgeAccessPolicy.isOperationAllowed(
                BridgeAccessPolicy.CallerRole.DIAGNOSTIC_APP,
                AntiPeepProtocol.OP_GET_HARDWARE_STATE,
            ),
        )
        assertTrue(
            BridgeAccessPolicy.isOperationAllowed(
                BridgeAccessPolicy.CallerRole.DIAGNOSTIC_APP,
                AntiPeepProtocol.OP_GET_DIAGNOSTIC_FACE_STATUS,
            ),
        )
        assertTrue(
            BridgeAccessPolicy.isOperationAllowed(
                BridgeAccessPolicy.CallerRole.DIAGNOSTIC_APP,
                AntiPeepProtocol.OP_SCAN_CONFLICT_MODULES,
            ),
        )

        val forbiddenForApp = listOf(
            AntiPeepProtocol.OP_START_SESSION,
            AntiPeepProtocol.OP_CANCEL_SESSION,
            AntiPeepProtocol.OP_REGISTER_ENGINE_HOST,
            AntiPeepProtocol.OP_HAS_ENROLLED_FACES,
        )
        for (op in forbiddenForApp) {
            assertFalse(
                "Diagnostic app must be blocked from op=$op",
                BridgeAccessPolicy.isOperationAllowed(BridgeAccessPolicy.CallerRole.DIAGNOSTIC_APP, op),
            )
        }
    }

    @Test
    fun bridgeRoleResolutionSupportsDedicatedUidSystemUiOnAndroid17() {
        val allowed = setOf(
            "android",
            "com.android.systemui",
            "com.android.incallui",
            "com.miui.notification",
        )

        // Legacy OS3 / OS4.0.5 shared uid=1000 SystemUI
        assertEquals(
            BridgeAccessPolicy.CallerRole.SYSTEM_UI_HOST,
            BridgeAccessPolicy.resolveRoleForPackages(
                isSystemOrRootUid = true,
                isPhoneUid = false,
                packagesForUid = null,
                isSystemUiVerifiedSystemApp = false,
                allowedClientPackages = allowed,
                systemUiPackage = "com.android.systemui",
                diagnosticAppPackage = "io.github.dopoil.hyperantipeep",
            ),
        )

        // Xiaomi 17 Pro Max OS4.0.8+ / Android 17 dedicated uid=10229 SystemUI (verified system app)
        assertEquals(
            BridgeAccessPolicy.CallerRole.SYSTEM_UI_HOST,
            BridgeAccessPolicy.resolveRoleForPackages(
                isSystemOrRootUid = false,
                isPhoneUid = false,
                packagesForUid = arrayOf("com.android.systemui"),
                isSystemUiVerifiedSystemApp = true,
                allowedClientPackages = allowed,
                systemUiPackage = "com.android.systemui",
                diagnosticAppPackage = "io.github.dopoil.hyperantipeep",
            ),
        )

        // Unverified non-system package claiming com.android.systemui MUST be rejected
        assertEquals(
            BridgeAccessPolicy.CallerRole.UNAUTHORIZED,
            BridgeAccessPolicy.resolveRoleForPackages(
                isSystemOrRootUid = false,
                isPhoneUid = false,
                packagesForUid = arrayOf("com.android.systemui"),
                isSystemUiVerifiedSystemApp = false,
                allowedClientPackages = allowed,
                systemUiPackage = "com.android.systemui",
                diagnosticAppPackage = "io.github.dopoil.hyperantipeep",
            ),
        )

        // InCallUI (dedicated uid=10131) -> PRIVILEGED_SCOPE (cannot register host)
        assertEquals(
            BridgeAccessPolicy.CallerRole.PRIVILEGED_SCOPE,
            BridgeAccessPolicy.resolveRoleForPackages(
                isSystemOrRootUid = false,
                isPhoneUid = false,
                packagesForUid = arrayOf("com.android.incallui"),
                isSystemUiVerifiedSystemApp = false,
                allowedClientPackages = allowed,
                systemUiPackage = "com.android.systemui",
                diagnosticAppPackage = "io.github.dopoil.hyperantipeep",
            ),
        )

        // Companion UI app -> DIAGNOSTIC_APP
        assertEquals(
            BridgeAccessPolicy.CallerRole.DIAGNOSTIC_APP,
            BridgeAccessPolicy.resolveRoleForPackages(
                isSystemOrRootUid = false,
                isPhoneUid = false,
                packagesForUid = arrayOf("io.github.dopoil.hyperantipeep"),
                isSystemUiVerifiedSystemApp = false,
                allowedClientPackages = allowed,
                systemUiPackage = "com.android.systemui",
                diagnosticAppPackage = "io.github.dopoil.hyperantipeep",
            ),
        )

        // Random third-party app -> UNAUTHORIZED
        assertEquals(
            BridgeAccessPolicy.CallerRole.UNAUTHORIZED,
            BridgeAccessPolicy.resolveRoleForPackages(
                isSystemOrRootUid = false,
                isPhoneUid = false,
                packagesForUid = arrayOf("com.example.untrusted"),
                isSystemUiVerifiedSystemApp = false,
                allowedClientPackages = allowed,
                systemUiPackage = "com.android.systemui",
                diagnosticAppPackage = "io.github.dopoil.hyperantipeep",
            ),
        )
    }
}
