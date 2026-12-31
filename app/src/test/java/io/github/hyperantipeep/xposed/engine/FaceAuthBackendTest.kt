package io.github.hyperantipeep.xposed.engine

import android.content.Context
import android.content.ContextWrapper
import android.hardware.face.FaceManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceAuthBackendTest {

    // Mirrors HyperOS 4 MiuiFaceManager(Context, FaceManager) on a TEE device (e.g. Xiaomi 15)
    private class FakeOs4TeeMiuiFaceManager(
        val context: Context,
        val mFaceManager: FaceManager?,
    ) {
        @Suppress("unused")
        val isSupportTee: Boolean = true
    }

    // Mirrors HyperOS 4 MiuiFaceManager(Context, FaceManager) on a non-TEE device
    private class FakeOs4NonTeeMiuiFaceManager(
        val context: Context,
        val mFaceManager: FaceManager?,
    ) {
        @Suppress("unused")
        val isSupportTee: Boolean = false
    }

    // Mirrors HyperOS 3 MiuiFaceManager(Context, IFaceService) shape
    private interface FakeIFaceService
    private class FakeOs3MiuiFaceManager(
        val context: Context,
        val service: FakeIFaceService?,
    )

    // Mirrors HyperOS 3 TEE MiuiFaceManager(Context, IFaceService) where isSupportTee = true
    private class FakeOs3TeeMiuiFaceManager(
        val context: Context,
        val service: FakeIFaceService?,
    ) {
        @Suppress("unused")
        val isSupportTee: Boolean = true
    }

    @Test
    fun instantiatesOs4TeeManagerWithStandardFaceManagerAndRejectsNullTeeDelegate() {
        val ctx = ContextWrapper(null)
        val stdFaceMgr = FaceManager()

        val tee = MiuiFaceAuthBackend.createDedicatedMiuiFaceManager(
            FakeOs4TeeMiuiFaceManager::class.java,
            ctx,
            stdFaceMgr,
        ) as? FakeOs4TeeMiuiFaceManager
        assertNotNull(tee)
        assertSame(ctx, tee!!.context)
        assertSame(stdFaceMgr, tee.mFaceManager)

        // When TEE is required but stdFaceMgr is unavailable, bail out so caller falls back to getSystemService
        val missingTee = MiuiFaceAuthBackend.createDedicatedMiuiFaceManager(
            FakeOs4TeeMiuiFaceManager::class.java,
            ctx,
            null,
        )
        assertNull(missingTee)

        // Non-TEE OS4 devices succeed even if stdFaceMgr is null
        val nonTee = MiuiFaceAuthBackend.createDedicatedMiuiFaceManager(
            FakeOs4NonTeeMiuiFaceManager::class.java,
            ctx,
            null,
        ) as? FakeOs4NonTeeMiuiFaceManager
        assertNotNull(nonTee)
        assertSame(ctx, nonTee!!.context)
        assertNull(nonTee.mFaceManager)
    }

    @Test
    fun instantiatesOs3TwoArgConstructorWithNullSecondArg() {
        val ctx = ContextWrapper(null)
        val stdFaceMgr = FaceManager()

        val os3 = MiuiFaceAuthBackend.createDedicatedMiuiFaceManager(
            FakeOs3MiuiFaceManager::class.java,
            ctx,
            stdFaceMgr,
        ) as? FakeOs3MiuiFaceManager
        assertNotNull(os3)
        assertSame(ctx, os3!!.context)
        assertNull(os3.service)

        // HyperOS 3 TEE manager must NOT be returned with a null IFaceService delegate
        val brokenOs3Tee = MiuiFaceAuthBackend.createDedicatedMiuiFaceManager(
            FakeOs3TeeMiuiFaceManager::class.java,
            ctx,
            stdFaceMgr,
        )
        assertNull(brokenOs3Tee)
    }

    @Test
    fun detectsTeeSecureCameraFlagAcrossOs3AndOs4ManagerShapes() {
        val ctx = ContextWrapper(null)
        val stdFaceMgr = FaceManager()
        val tee = FakeOs4TeeMiuiFaceManager(ctx, stdFaceMgr)
        val nonTee = FakeOs4NonTeeMiuiFaceManager(ctx, null)
        val os3 = FakeOs3MiuiFaceManager(ctx, null)

        assertTrue(MiuiFaceAuthBackend.detectTeeSecureCamera(tee))
        assertFalse(MiuiFaceAuthBackend.detectTeeSecureCamera(nonTee))
        assertFalse(MiuiFaceAuthBackend.detectTeeSecureCamera(os3))
        assertFalse(MiuiFaceAuthBackend.detectTeeSecureCamera(null))
    }

    @Test
    fun authenticationCallbackRoutesMultiFaceCode27FromBothHelpAndAcquired() {
        var multiFaceHints = 0
        val lowLightCodes = mutableListOf<Int>()
        var succeeded = 0
        var failed = 0
        var lastError = 0
        val listener = object : FaceAuthListener {
            override fun onSucceeded() {
                succeeded++
            }

            override fun onFailed() {
                failed++
            }

            override fun onError(errorCode: Int, errString: CharSequence?) {
                lastError = errorCode
            }

            override fun onMultiFaceHint() {
                multiFaceHints++
            }

            override fun onLowLightHint(code: Int) {
                lowLightCodes.add(code)
            }
        }

        val callback = MiuiFaceAuthBackend.createAuthenticationCallback(listener)

        // Low-light help/acquired hints route to onLowLightHint without triggering multi-face
        callback.onAuthenticationHelp(5, "光线太暗")
        callback.onAuthenticationAcquired(AntiPeepProtocol.FACE_ACQUIRED_TOO_DARK)
        callback.onAuthenticationHelp(AntiPeepProtocol.MIUI_FACE_ACQUIRED_DARKLIGHT, null)
        callback.onAuthenticationAcquired(1)
        assertEquals(0, multiFaceHints)
        assertEquals(
            listOf(5, AntiPeepProtocol.FACE_ACQUIRED_TOO_DARK, AntiPeepProtocol.MIUI_FACE_ACQUIRED_DARKLIGHT),
            lowLightCodes,
        )

        // HyperOS MiuiFaceManager.sendAcquiredResult delivers MG_UNLOCK_FACE_MULTI (27) via onAuthenticationHelp
        callback.onAuthenticationHelp(AntiPeepProtocol.MIUI_FACE_ACQUIRED_MULTI_FACE, "多张人脸")
        assertEquals(1, multiFaceHints)

        // Standard FaceManager path via onAuthenticationAcquired also remains active
        callback.onAuthenticationAcquired(AntiPeepProtocol.MIUI_FACE_ACQUIRED_MULTI_FACE)
        assertEquals(2, multiFaceHints)

        callback.onAuthenticationSucceeded(null)
        callback.onAuthenticationFailed()
        callback.onAuthenticationError(AntiPeepProtocol.MIUI_FACE_ERROR_TIMEOUT, "timeout")
        assertEquals(1, succeeded)
        assertEquals(1, failed)
        assertEquals(AntiPeepProtocol.MIUI_FACE_ERROR_TIMEOUT, lastError)
    }
}
