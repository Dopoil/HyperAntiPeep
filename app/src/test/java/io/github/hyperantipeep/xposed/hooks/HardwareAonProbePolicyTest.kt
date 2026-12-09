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
    fun bridgeAccessPolicyConfinesDiagnosticAppToReadOnlyOpsOnly() {
        val allOps = listOf(
            AntiPeepProtocol.OP_PING,
            AntiPeepProtocol.OP_HAS_ENROLLED_FACES,
            AntiPeepProtocol.OP_GET_HARDWARE_STATE,
            AntiPeepProtocol.OP_START_SESSION,
            AntiPeepProtocol.OP_CANCEL_SESSION,
            AntiPeepProtocol.OP_REGISTER_ENGINE_HOST,
            AntiPeepProtocol.OP_GET_DIAGNOSTIC_FACE_STATUS,
        )

        // Privileged HyperOS scopes may invoke every bridge op
        for (op in allOps) {
            assertTrue(
                "Privileged scope should be allowed op=$op",
                BridgeAccessPolicy.isOperationAllowed(BridgeAccessPolicy.CallerRole.PRIVILEGED_SCOPE, op),
            )
            assertFalse(
                "Unauthorized caller must be denied op=$op",
                BridgeAccessPolicy.isOperationAllowed(BridgeAccessPolicy.CallerRole.UNAUTHORIZED, op),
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
}
