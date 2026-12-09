package io.github.hyperantipeep.data

import io.github.hyperantipeep.ui.tabs.isLoadedVersionOutdated
import io.github.hyperantipeep.xposed.engine.AntiPeepProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HyperOsDiagnosticsTest {

    @Test
    fun faceStatusUsesAuthoritativeLiveBridgeOnOs3AndOs4TeeDevices() {
        // HyperOS 4 Xiaomi 15 (TEE): face_unlock_has_feature is never written (-1 or 0) and com.miui.face is absent,
        // but live privileged bridge reads FaceManager.hasEnrolledTemplates() == true.
        assertEquals(
            FaceRecognitionStatus.ENROLLED_READY,
            HyperOsDiagnostics.resolveFaceRecognitionStatusPure(
                bridgeFaceStatus = AntiPeepProtocol.FACE_DIAG_ENROLLED,
                hasFeatureSetting = -1,
                validFeatureSetting = 1,
                hasFaceHardware = true,
                isTeeHint = true,
                biometricNoneEnrolled = false,
            ),
        )

        // Post-install enrollment or template deletion on TEE immediately flips via live bridge
        assertEquals(
            FaceRecognitionStatus.SUPPORTED_NOT_ENROLLED,
            HyperOsDiagnostics.resolveFaceRecognitionStatusPure(
                bridgeFaceStatus = AntiPeepProtocol.FACE_DIAG_NOT_ENROLLED,
                hasFeatureSetting = 1, // even if stale migrated backup key exists
                validFeatureSetting = 1,
                hasFaceHardware = true,
                isTeeHint = true,
                biometricNoneEnrolled = false,
            ),
        )

        assertEquals(
            FaceRecognitionStatus.UNAVAILABLE,
            HyperOsDiagnostics.resolveFaceRecognitionStatusPure(
                bridgeFaceStatus = AntiPeepProtocol.FACE_DIAG_UNAVAILABLE,
                hasFeatureSetting = -1,
                validFeatureSetting = 1,
                hasFaceHardware = false,
                isTeeHint = false,
                biometricNoneEnrolled = false,
            ),
        )
    }

    @Test
    fun faceStatusPreActivationFallbackHandlesTeeAndNonTeeHonestly() {
        // OS3/OS4 non-TEE (e.g. Xiaomi 12S): Settings.Secure.face_unlock_has_feature works even before activation
        assertEquals(
            FaceRecognitionStatus.ENROLLED_READY,
            HyperOsDiagnostics.resolveFaceRecognitionStatusPure(
                bridgeFaceStatus = AntiPeepProtocol.FACE_DIAG_UNKNOWN,
                hasFeatureSetting = 1,
                validFeatureSetting = 1,
                hasFaceHardware = true,
                isTeeHint = false,
                biometricNoneEnrolled = false,
            ),
        )
        // Non-TEE invalidated or zero face template
        assertEquals(
            FaceRecognitionStatus.SUPPORTED_NOT_ENROLLED,
            HyperOsDiagnostics.resolveFaceRecognitionStatusPure(
                bridgeFaceStatus = AntiPeepProtocol.FACE_DIAG_UNKNOWN,
                hasFeatureSetting = 1,
                validFeatureSetting = 0,
                hasFaceHardware = true,
                isTeeHint = false,
                biometricNoneEnrolled = false,
            ),
        )
        assertEquals(
            FaceRecognitionStatus.SUPPORTED_NOT_ENROLLED,
            HyperOsDiagnostics.resolveFaceRecognitionStatusPure(
                bridgeFaceStatus = AntiPeepProtocol.FACE_DIAG_UNKNOWN,
                hasFeatureSetting = 0,
                validFeatureSetting = 1,
                hasFaceHardware = true,
                isTeeHint = false,
                biometricNoneEnrolled = false,
            ),
        )

        // OS3/OS4 TEE before module activation / reboot: MUST NOT falsely report "未录入"
        assertEquals(
            FaceRecognitionStatus.SUPPORTED_PENDING_VERIFICATION,
            HyperOsDiagnostics.resolveFaceRecognitionStatusPure(
                bridgeFaceStatus = AntiPeepProtocol.FACE_DIAG_UNKNOWN,
                hasFeatureSetting = -1,
                validFeatureSetting = 1,
                hasFaceHardware = true,
                isTeeHint = true,
                biometricNoneEnrolled = false,
            ),
        )
        // TEE with migrated stale face_unlock_has_feature=1 still waits for authoritative bridge
        assertEquals(
            FaceRecognitionStatus.SUPPORTED_PENDING_VERIFICATION,
            HyperOsDiagnostics.resolveFaceRecognitionStatusPure(
                bridgeFaceStatus = AntiPeepProtocol.FACE_DIAG_UNKNOWN,
                hasFeatureSetting = 1,
                validFeatureSetting = 1,
                hasFaceHardware = true,
                isTeeHint = true,
                biometricNoneEnrolled = false,
            ),
        )
        // TEE where BiometricManager proves zero biometrics of any kind are enrolled -> definitively NOT_ENROLLED
        assertEquals(
            FaceRecognitionStatus.SUPPORTED_NOT_ENROLLED,
            HyperOsDiagnostics.resolveFaceRecognitionStatusPure(
                bridgeFaceStatus = AntiPeepProtocol.FACE_DIAG_UNKNOWN,
                hasFeatureSetting = -1,
                validFeatureSetting = 1,
                hasFaceHardware = true,
                isTeeHint = true,
                biometricNoneEnrolled = true,
            ),
        )
        // Device without face hardware at all
        assertEquals(
            FaceRecognitionStatus.UNAVAILABLE,
            HyperOsDiagnostics.resolveFaceRecognitionStatusPure(
                bridgeFaceStatus = AntiPeepProtocol.FACE_DIAG_UNKNOWN,
                hasFeatureSetting = -1,
                validFeatureSetting = 1,
                hasFaceHardware = false,
                isTeeHint = false,
                biometricNoneEnrolled = false,
            ),
        )
    }

    @Test
    fun lockscreenNotificationPolicyDistinguishesDisabledShowHideAndUnknown() {
        // show == 0 MUST resolve to DISABLED, never falsely SHOW_CONTENT ("明文显示")
        assertEquals(
            LockscreenNotificationPolicy.DISABLED,
            HyperOsDiagnostics.resolveLockscreenNotificationPolicy(showNotifications = 0, allowPrivate = 0),
        )
        assertEquals(
            LockscreenNotificationPolicy.DISABLED,
            HyperOsDiagnostics.resolveLockscreenNotificationPolicy(showNotifications = 0, allowPrivate = 1),
        )
        assertEquals(
            LockscreenNotificationPolicy.HIDE_CONTENT,
            HyperOsDiagnostics.resolveLockscreenNotificationPolicy(showNotifications = 1, allowPrivate = 0),
        )
        assertEquals(
            LockscreenNotificationPolicy.SHOW_CONTENT,
            HyperOsDiagnostics.resolveLockscreenNotificationPolicy(showNotifications = 1, allowPrivate = 1),
        )
        assertEquals(
            LockscreenNotificationPolicy.UNKNOWN,
            HyperOsDiagnostics.resolveLockscreenNotificationPolicy(showNotifications = -1, allowPrivate = -1),
        )
        assertEquals(
            LockscreenNotificationPolicy.UNKNOWN,
            HyperOsDiagnostics.resolveLockscreenNotificationPolicy(showNotifications = 1, allowPrivate = -1),
        )
    }

    @Test
    fun lockscreenFaceUnlockConflictIgnoresStaleToggleWhenNoFaceEnrolled() {
        assertEquals(
            LockscreenFaceUnlockConflictState.NO_FACE_ENROLLED,
            HyperOsDiagnostics.resolveLockscreenFaceUnlockConflict(
                rawLockSetting = 1,
                faceStatus = FaceRecognitionStatus.SUPPORTED_NOT_ENROLLED,
            ),
        )
        assertEquals(
            LockscreenFaceUnlockConflictState.NO_FACE_ENROLLED,
            HyperOsDiagnostics.resolveLockscreenFaceUnlockConflict(
                rawLockSetting = 1,
                faceStatus = FaceRecognitionStatus.UNAVAILABLE,
            ),
        )
        assertEquals(
            LockscreenFaceUnlockConflictState.DISABLED,
            HyperOsDiagnostics.resolveLockscreenFaceUnlockConflict(
                rawLockSetting = 0,
                faceStatus = FaceRecognitionStatus.ENROLLED_READY,
            ),
        )
        assertEquals(
            LockscreenFaceUnlockConflictState.ENABLED_CONFLICT,
            HyperOsDiagnostics.resolveLockscreenFaceUnlockConflict(
                rawLockSetting = 1,
                faceStatus = FaceRecognitionStatus.ENROLLED_READY,
            ),
        )
        assertEquals(
            LockscreenFaceUnlockConflictState.UNKNOWN,
            HyperOsDiagnostics.resolveLockscreenFaceUnlockConflict(
                rawLockSetting = -1,
                faceStatus = FaceRecognitionStatus.ENROLLED_READY,
            ),
        )
    }

    @Test
    fun hardwareAonDiagnosticStatusReflectsBridgeAndFallbackSignals() {
        assertEquals(
            HardwareAonStatus.NATIVE_AON_PRESENT,
            HyperOsDiagnostics.resolveHardwareAonStatusPure(
                bridgeHwState = AntiPeepProtocol.HW_STATE_NATIVE_AON_PRESENT,
                hasAonPackage = false,
                aonFacePropSupported = false,
            ),
        )
        assertEquals(
            HardwareAonStatus.FACE_2D_ONLY,
            HyperOsDiagnostics.resolveHardwareAonStatusPure(
                bridgeHwState = AntiPeepProtocol.HW_STATE_NATIVE_AON_ABSENT,
                hasAonPackage = true,
                aonFacePropSupported = true,
            ),
        )
        assertEquals(
            HardwareAonStatus.HARDWARE_AON_UNVERIFIED,
            HyperOsDiagnostics.resolveHardwareAonStatusPure(
                bridgeHwState = AntiPeepProtocol.HW_STATE_UNKNOWN,
                hasAonPackage = true,
                aonFacePropSupported = true,
            ),
        )
        assertEquals(
            HardwareAonStatus.FACE_2D_ONLY,
            HyperOsDiagnostics.resolveHardwareAonStatusPure(
                bridgeHwState = AntiPeepProtocol.HW_STATE_UNKNOWN,
                hasAonPackage = false,
                aonFacePropSupported = false,
            ),
        )
        assertEquals(
            HardwareAonStatus.UNKNOWN,
            HyperOsDiagnostics.resolveHardwareAonStatusPure(
                bridgeHwState = AntiPeepProtocol.HW_STATE_UNKNOWN,
                hasAonPackage = true,
                aonFacePropSupported = false,
            ),
        )
    }

    @Test
    fun snapshotDerivedPropertiesAndScopeVersionMismatchAreAccurate() {
        val noFaceSnapshot = HyperOsEnvironmentSnapshot(
            marketName = "Xiaomi 15",
            modelCode = "24129PN74C",
            deviceCodename = "dada",
            socModel = "SM8750",
            androidRelease = "17",
            sdkInt = 37,
            hyperOsDisplayVersion = "HyperOS 4.0.5",
            osBuildIncremental = "OS4.0.5.0.XOCCNXM",
            faceRecognitionStatus = FaceRecognitionStatus.SUPPORTED_NOT_ENROLLED,
            nativeHeadsUpSwitchState = 1,
            nativeLockscreenFaceUnlockState = 1,
            lockscreenShowNotifications = 0,
            lockscreenAllowPrivateNotifications = 0,
        )
        assertFalse(noFaceSnapshot.isNativeLockscreenFaceUnlockEnabled)
        assertEquals(LockscreenNotificationPolicy.DISABLED, noFaceSnapshot.lockscreenNotificationPolicy)
        assertFalse(noFaceSnapshot.lockscreenRedactsByDefault)

        assertTrue(isLoadedVersionOutdated(loadedVersionCode = 2L, currentVersionCode = 3L))
        assertFalse(isLoadedVersionOutdated(loadedVersionCode = 3L, currentVersionCode = 3L))
        assertFalse(isLoadedVersionOutdated(loadedVersionCode = 0L, currentVersionCode = 3L))
    }
}
