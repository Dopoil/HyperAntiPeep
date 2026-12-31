package io.github.hyperantipeep.xposed.engine

import android.view.WindowManager
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.LowLightFillMode
import io.github.hyperantipeep.config.MultiFaceStrategy
import io.github.hyperantipeep.config.TargetScope
import io.github.hyperantipeep.xposed.hooks.FillLightAction
import io.github.hyperantipeep.xposed.hooks.FillLightScene
import io.github.hyperantipeep.xposed.hooks.LowLightFillLightPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.PriorityQueue

class LowLightOptimizationTest {

    private class FakeScheduler : EngineScheduler {
        private var currentMs: Long = 1_000L
        private var seq: Long = 0L

        private data class Entry(
            val runAtMs: Long,
            val order: Long,
            val action: () -> Unit,
            var canceled: Boolean = false,
        ) : Comparable<Entry> {
            override fun compareTo(other: Entry): Int {
                val c = runAtMs.compareTo(other.runAtMs)
                return if (c != 0) c else order.compareTo(other.order)
            }
        }

        private val queue = PriorityQueue<Entry>()

        override fun nowMs(): Long = currentMs

        override fun post(action: () -> Unit) {
            queue.add(Entry(currentMs, ++seq, action))
        }

        override fun postDelayed(delayMs: Long, action: () -> Unit): ScheduledTask {
            val entry = Entry(currentMs + delayMs.coerceAtLeast(0L), ++seq, action)
            queue.add(entry)
            return object : ScheduledTask {
                override fun cancel() {
                    entry.canceled = true
                }
            }
        }

        fun drainNow() {
            while (true) {
                val next = queue.peek() ?: break
                if (next.runAtMs > currentMs) break
                queue.poll()
                if (!next.canceled) next.action()
            }
        }

        fun advanceBy(deltaMs: Long) {
            val target = currentMs + deltaMs.coerceAtLeast(0L)
            while (true) {
                val next = queue.peek() ?: break
                if (next.runAtMs > target) break
                queue.poll()
                if (next.canceled) continue
                currentMs = next.runAtMs
                next.action()
            }
            currentMs = target
        }
    }

    private class FakeFaceBackend : FaceAuthBackend {
        data class Attempt(val listener: FaceAuthListener, var canceled: Boolean = false)
        val attempts = mutableListOf<Attempt>()
        val latest: Attempt get() = attempts.last()

        override fun hasEnrolledFaces(userId: Int): Boolean = true
        override fun resolveEffectiveUserId(requestedUserId: Int): Int = requestedUserId
        override fun isInteractive(): Boolean = true
        override fun authenticate(userId: Int, listener: FaceAuthListener): CancelHandle {
            val a = Attempt(listener)
            attempts.add(a)
            return object : CancelHandle {
                override val isCanceled: Boolean get() = a.canceled
                override fun cancel() {
                    a.canceled = true
                }
            }
        }
    }

    private class FakeMultiFaceProbe : MultiFaceProbe {
        data class Call(val lowLightHint: Boolean, val onResult: (MultiFaceResult) -> Unit)
        val calls = mutableListOf<Call>()
        val latest: Call get() = calls.last()

        override fun isSupported(): Boolean = true
        override fun probe(onResult: (MultiFaceResult) -> Unit): CancelHandle = probe(false, onResult)
        override fun probe(isLowLightHint: Boolean, onResult: (MultiFaceResult) -> Unit): CancelHandle {
            calls.add(Call(isLowLightHint, onResult))
            return object : CancelHandle {
                override val isCanceled: Boolean = false
                override fun cancel() = Unit
            }
        }
    }

    private class FakeAmbientLight(var lux: Float?) : AmbientLightProvider {
        var activeCalls = 0
        var inactiveCalls = 0
        var isActive = false
        private var listener: ((Float) -> Unit)? = null

        override fun onSessionActiveChanged(active: Boolean) {
            isActive = active
            if (active) activeCalls++ else inactiveCalls++
        }

        override fun currentLux(): Float? = lux

        override fun setOnLuxChangedListener(listener: ((Float) -> Unit)?) {
            this.listener = listener
        }

        fun emitLux(newLux: Float) {
            lux = newLux
            if (isActive) {
                listener?.invoke(newLux)
            }
        }
    }

    private class RecordingCallback : AntiPeepClientCallback {
        val verdicts = mutableListOf<Pair<Int, Int>>()
        override fun onVerdict(faceCount: Int, verdict: Int, flags: Int): Boolean {
            verdicts.add(faceCount to verdict)
            return true
        }

        override fun onError(errorCode: Int): Boolean = true
        override fun attachDeathRecipient(onDied: () -> Unit): (() -> Unit) = {}
    }

    private val silentLogger = object : EngineLogger {
        override fun d(msg: String) = Unit
        override fun i(msg: String) = Unit
        override fun w(msg: String) = Unit
    }

    @Test
    fun lowLightAcquiredHintDetectionCoversAospMiuiAndLocalizedStrings() {
        assertTrue(AntiPeepProtocol.isLowLightAcquiredHint(AntiPeepProtocol.FACE_ACQUIRED_TOO_DARK))
        assertTrue(AntiPeepProtocol.isLowLightAcquiredHint(AntiPeepProtocol.MIUI_FACE_ACQUIRED_DARKLIGHT))
        assertTrue(AntiPeepProtocol.isLowLightAcquiredHint(0, "环境光线太暗，请移至明亮处"))
        assertTrue(AntiPeepProtocol.isLowLightAcquiredHint(22, "Face too dark"))

        assertFalse(AntiPeepProtocol.isLowLightAcquiredHint(AntiPeepProtocol.MIUI_FACE_ACQUIRED_MULTI_FACE, "多张人脸"))
        assertFalse(AntiPeepProtocol.isLowLightAcquiredHint(AntiPeepProtocol.FACE_ACQUIRED_INSUFFICIENT, "请正视屏幕"))
        assertFalse(AntiPeepProtocol.isLowLightAcquiredHint(AntiPeepProtocol.FACE_ACQUIRED_TOO_BRIGHT, "光线过亮"))
    }

    @Test
    fun watchdogTimeoutPreservesNormalLightAndExtendsInLowLight() {
        val cfg = ConfigSnapshot(initialTimeoutMs = 2_500)
        assertEquals(2_500L, LowLightPolicy.resolveWatchdogTimeoutMs(cfg, isPresenceRecheck = false, isLowLight = false))
        assertEquals(500L, LowLightPolicy.resolveWatchdogTimeoutMs(cfg, isPresenceRecheck = true, isLowLight = false))

        assertEquals(
            AntiPeepProtocol.LOW_LIGHT_INITIAL_TIMEOUT_MS,
            LowLightPolicy.resolveWatchdogTimeoutMs(cfg, isPresenceRecheck = false, isLowLight = true),
        )
        assertEquals(
            AntiPeepProtocol.LOW_LIGHT_RECHECK_TIMEOUT_MS,
            LowLightPolicy.resolveWatchdogTimeoutMs(cfg, isPresenceRecheck = true, isLowLight = true),
        )

        // Respects smaller configured initial timeout on recheck ceiling
        val tightCfg = ConfigSnapshot(initialTimeoutMs = 1_000)
        assertEquals(1_000L, LowLightPolicy.resolveWatchdogTimeoutMs(tightCfg, isPresenceRecheck = true, isLowLight = true))
    }

    @Test
    fun camera2LowLightAeCompensationAndFpsSelectionChooseSafeLongExposureSettings() {
        // 1/6 EV steps up to +12 -> target +1.5 EV = +9 steps
        assertEquals(9, LowLightPolicy.computeCamera2LowLightAeCompensation(-12, 12, 1, 6, 1.5f))
        // Clamped when sensor upper limit is smaller than requested steps
        assertEquals(4, LowLightPolicy.computeCamera2LowLightAeCompensation(-4, 4, 1, 6, 1.5f))
        // Unsupported compensation returns 0
        assertEquals(0, LowLightPolicy.computeCamera2LowLightAeCompensation(0, 0, 1, 3, 1.5f))

        // Prefers variable [10, 30] over fixed [15, 15] or high-floor [24, 30]
        val picked = LowLightPolicy.selectLowLightFpsRange(
            listOf(15 to 15, 24 to 30, 30 to 30, 10 to 30, 15 to 30)
        )
        assertEquals(10 to 30, picked)

        // Returns null if only fixed or bright-only ranges exist
        assertNull(LowLightPolicy.selectLowLightFpsRange(listOf(30 to 30, 24 to 30)))
    }

    @Test
    fun adaptiveLowLightLutLiftsDimFacesWithoutAmplifyingCoveredLensNoise() {
        // Bright light -> exact identity
        val bright = LowLightPolicy.buildAdaptiveLowLightLut(meanY = 95f, p02 = 20, p98 = 210)
        assertEquals(0f, bright[0], 0.001f)
        assertEquals(100f, bright[100], 0.001f)
        assertEquals(255f, bright[255], 0.001f)

        // Real dim scene (face in [8..64] range) -> strong lift + contrast stretch
        val dimWithFace = LowLightPolicy.buildAdaptiveLowLightLut(meanY = 22f, p02 = 8, p98 = 64)
        assertTrue("Expected dim mid-tone (32) lifted > 150, got ${dimWithFace[32]}", dimWithFace[32] > 150f)

        // Pitch-black covered lens (span = 4 < 16) -> no noise stretching, pixel 4 remains muted
        val coveredLens = LowLightPolicy.buildAdaptiveLowLightLut(meanY = 4f, p02 = 2, p98 = 6)
        assertTrue("Expected covered-lens pixel (4) < 60, got ${coveredLens[4]}", coveredLens[4] < 60f)
    }

    @Test
    fun fillLightPolicyEnforcesBrightRoomGuardScenesCooldownsAndBrightnessFloor() {
        val lockOnlyCfg = ConfigSnapshot(
            masterEnabled = true,
            lowLightFillMode = LowLightFillMode.LOCKSCREEN_ONLY,
            lowLightFillMaxBrightness = 40,
        )

        // Scene gating
        assertTrue(LowLightFillLightPolicy.isSceneAllowed(lockOnlyCfg, FillLightScene.LOCKSCREEN))
        assertFalse(LowLightFillLightPolicy.isSceneAllowed(lockOnlyCfg, FillLightScene.HEADS_UP))
        assertFalse(
            LowLightFillLightPolicy.isSceneAllowed(
                lockOnlyCfg.copy(lowLightFillMode = LowLightFillMode.OFF),
                FillLightScene.LOCKSCREEN,
            )
        )

        // Bright room (> 15 lux) NEVER triggers fill-light, even with manual tap + HAL hint
        assertEquals(
            FillLightAction.IGNORE,
            LowLightFillLightPolicy.evaluate(
                config = lockOnlyCfg,
                activeScene = FillLightScene.LOCKSCREEN,
                needsOwnerVerification = true,
                interactive = true,
                ambientLux = 25f,
                halLowLightHint = true,
                cameraMeanY = 18f,
                manualRequest = true,
                currentlyShowing = false,
                nowMs = 10_000L,
                lastAutoEndedAtMs = 0L,
                lastManualEndedAtMs = 0L,
            ),
        )

        // Dark room without HAL hint yet -> delayed auto trigger (350ms grace), then SHOW_NOW once elapsed
        assertEquals(
            FillLightAction.SCHEDULE_DELAYED,
            LowLightFillLightPolicy.evaluate(
                config = lockOnlyCfg,
                activeScene = FillLightScene.LOCKSCREEN,
                needsOwnerVerification = true,
                interactive = true,
                ambientLux = 1.5f,
                halLowLightHint = false,
                cameraMeanY = null,
                manualRequest = false,
                currentlyShowing = false,
                nowMs = 10_000L,
                lastAutoEndedAtMs = 0L,
                lastManualEndedAtMs = 0L,
                delayElapsed = false,
            ),
        )
        assertEquals(
            FillLightAction.SHOW_NOW,
            LowLightFillLightPolicy.evaluate(
                config = lockOnlyCfg,
                activeScene = FillLightScene.LOCKSCREEN,
                needsOwnerVerification = true,
                interactive = true,
                ambientLux = 1.5f,
                halLowLightHint = false,
                cameraMeanY = null,
                manualRequest = false,
                currentlyShowing = false,
                nowMs = 10_350L,
                lastAutoEndedAtMs = 0L,
                lastManualEndedAtMs = 0L,
                delayElapsed = true,
            ),
        )
        // Bright room remains blocked even when delayElapsed == true
        assertEquals(
            FillLightAction.IGNORE,
            LowLightFillLightPolicy.evaluate(
                config = lockOnlyCfg,
                activeScene = FillLightScene.LOCKSCREEN,
                needsOwnerVerification = true,
                interactive = true,
                ambientLux = 25f,
                halLowLightHint = false,
                cameraMeanY = null,
                manualRequest = false,
                currentlyShowing = false,
                nowMs = 10_350L,
                lastAutoEndedAtMs = 0L,
                lastManualEndedAtMs = 0L,
                delayElapsed = true,
            ),
        )

        // Dark room WITH HAL hint -> immediate SHOW_NOW
        assertEquals(
            FillLightAction.SHOW_NOW,
            LowLightFillLightPolicy.evaluate(
                config = lockOnlyCfg,
                activeScene = FillLightScene.LOCKSCREEN,
                needsOwnerVerification = true,
                interactive = true,
                ambientLux = 1.5f,
                halLowLightHint = true,
                cameraMeanY = null,
                manualRequest = false,
                currentlyShowing = false,
                nowMs = 10_000L,
                lastAutoEndedAtMs = 0L,
                lastManualEndedAtMs = 0L,
            ),
        )

        // Auto cooldown (8s) blocks repeated auto pulsing, while manual tap overrides auto cooldown
        assertEquals(
            FillLightAction.IGNORE,
            LowLightFillLightPolicy.evaluate(
                config = lockOnlyCfg,
                activeScene = FillLightScene.LOCKSCREEN,
                needsOwnerVerification = true,
                interactive = true,
                ambientLux = 1.0f,
                halLowLightHint = true,
                cameraMeanY = null,
                manualRequest = false,
                currentlyShowing = false,
                nowMs = 15_000L,
                lastAutoEndedAtMs = 10_000L,
                lastManualEndedAtMs = 0L,
            ),
        )
        assertEquals(
            FillLightAction.SHOW_NOW,
            LowLightFillLightPolicy.evaluate(
                config = lockOnlyCfg,
                activeScene = FillLightScene.LOCKSCREEN,
                needsOwnerVerification = true,
                interactive = true,
                ambientLux = 1.0f,
                halLowLightHint = false,
                cameraMeanY = null,
                manualRequest = true,
                currentlyShowing = false,
                nowMs = 15_000L,
                lastAutoEndedAtMs = 10_000L,
                lastManualEndedAtMs = 0L,
            ),
        )

        // Never dims an already bright display; 1:1 exact 1%-step target for both lockscreen and heads-up
        assertEquals(
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE,
            LowLightFillLightPolicy.computeTargetScreenBrightness(lockOnlyCfg, FillLightScene.LOCKSCREEN, 0.70f),
            0.001f,
        )
        assertEquals(
            0.40f,
            LowLightFillLightPolicy.computeTargetScreenBrightness(lockOnlyCfg, FillLightScene.LOCKSCREEN, 0.05f),
            0.0001f,
        )
        val bothScenes41 = lockOnlyCfg.copy(
            lowLightFillMode = LowLightFillMode.LOCKSCREEN_AND_HEADS_UP,
            lowLightFillMaxBrightness = 41,
        )
        assertEquals(
            0.41f,
            LowLightFillLightPolicy.computeTargetScreenBrightness(bothScenes41, FillLightScene.LOCKSCREEN, 0.05f),
            0.0001f,
        )
        assertEquals(
            0.41f,
            LowLightFillLightPolicy.computeTargetScreenBrightness(bothScenes41, FillLightScene.HEADS_UP, 0.05f),
            0.0001f,
        )
        val full100 = lockOnlyCfg.copy(lowLightFillMaxBrightness = 100)
        assertEquals(
            1.00f,
            LowLightFillLightPolicy.computeTargetScreenBrightness(full100, FillLightScene.LOCKSCREEN, 0.03f),
            0.0001f,
        )
    }

    @Test
    fun progressiveRampStartsAtCurrentBrightnessHitsExactCapAndAdaptsHaloAcrossScreenSizes() {
        // Starts seamlessly at actual dark-room brightness (0.03f), rises monotonically, hits exact 41%
        val p0 = LowLightFillLightPolicy.computeRampBrightness(0.03f, 0.41f, 0.0f)
        val p25 = LowLightFillLightPolicy.computeRampBrightness(0.03f, 0.41f, 0.25f)
        val p50 = LowLightFillLightPolicy.computeRampBrightness(0.03f, 0.41f, 0.50f)
        val p75 = LowLightFillLightPolicy.computeRampBrightness(0.03f, 0.41f, 0.75f)
        val p100 = LowLightFillLightPolicy.computeRampBrightness(0.03f, 0.41f, 1.0f)
        assertEquals(0.03f, p0, 0.0001f)
        assertTrue(p0 < p25 && p25 < p50 && p50 < p75 && p75 < p100)
        assertEquals(0.41f, p100, 0.0001f)

        // Never dims if display is already brighter than target
        assertEquals(
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE,
            LowLightFillLightPolicy.computeRampBrightness(0.60f, 0.41f, 0.50f),
            0.0001f,
        )

        // Halo optional toggle & overlay attach skip when bright screen + halo disabled
        val haloOffCfg = ConfigSnapshot(
            masterEnabled = true,
            lowLightFillMode = LowLightFillMode.LOCKSCREEN_ONLY,
            lowLightFillMaxBrightness = 40,
            lowLightHaloEnabled = false,
        )
        assertEquals(0, LowLightFillLightPolicy.computeHaloEdgeAlpha(haloOffCfg, FillLightScene.LOCKSCREEN))
        assertFalse(LowLightFillLightPolicy.shouldAttachOverlay(haloOffCfg, FillLightScene.LOCKSCREEN, 0.55f))
        assertTrue(LowLightFillLightPolicy.shouldAttachOverlay(haloOffCfg, FillLightScene.LOCKSCREEN, 0.05f))

        val haloOnCfg = haloOffCfg.copy(lowLightHaloEnabled = true)
        val maxAlpha = LowLightFillLightPolicy.computeHaloEdgeAlpha(haloOnCfg, FillLightScene.LOCKSCREEN)
        assertTrue(maxAlpha in 140..235)
        assertTrue(LowLightFillLightPolicy.shouldAttachOverlay(haloOnCfg, FillLightScene.LOCKSCREEN, 0.55f))
        assertEquals(0, LowLightFillLightPolicy.computeRampHaloAlpha(maxAlpha, 0f))
        val midAlpha = LowLightFillLightPolicy.computeRampHaloAlpha(maxAlpha, 0.5f)
        assertTrue(midAlpha in 1 until maxAlpha)
        assertEquals(maxAlpha, LowLightFillLightPolicy.computeRampHaloAlpha(maxAlpha, 1.0f))

        // Screen-adaptive physical dp width (10..50 dp) with ultra-narrow cover screen 30% safety clamp
        assertEquals(66f, LowLightFillLightPolicy.computeHaloWidthPx(24, 2.75f, 1080), 0.01f)
        assertEquals(27.5f, LowLightFillLightPolicy.computeHaloWidthPx(10, 2.75f, 1080), 0.01f)
        assertEquals(137.5f, LowLightFillLightPolicy.computeHaloWidthPx(50, 2.75f, 1080), 0.01f)
        // Tiny cover screen (320px wide, 3.0 density): 50dp = 150px clamped to 30% of 320 = 96px
        assertEquals(96f, LowLightFillLightPolicy.computeHaloWidthPx(50, 3.0f, 320), 0.01f)
    }

    @Test
    fun enginePushesAsyncFirstAmbientLuxSampleAndExtendsWatchdog() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val ambient = FakeAmbientLight(lux = null) // first sensor frame not yet arrived at t=0
        val signals = mutableListOf<LowLightSignal>()
        val cfg = ConfigSnapshot(initialTimeoutMs = 2_500, multiFaceEnabled = false)
        val engine = AntiPeepEngine(
            backend = backend,
            scheduler = scheduler,
            configProvider = { cfg },
            logger = silentLogger,
            ambientLightProvider = ambient,
            lowLightObserver = { signals.add(it) },
        )
        val cb = RecordingCallback()
        val token = Any()

        engine.startSession(token, cb, userId = 0, opPackageName = TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        assertNull(signals.last().ambientLux)

        // 120ms later, Sensor.TYPE_LIGHT delivers its first reading (0.5 lux) asynchronously
        scheduler.advanceBy(120L)
        ambient.emitLux(0.5f)
        scheduler.drainNow()

        assertEquals(0.5f, signals.last().ambientLux ?: -1f, 0.001f)
        assertTrue(signals.last().needsOwnerVerification)

        // Watchdog must now extend past 2500ms (to 3400ms) without canceling at 2600ms
        scheduler.advanceBy(2_600L)
        assertFalse("Async low-light sensor reading should extend watchdog past 2500ms", backend.latest.canceled)

        engine.cancelSession(token, TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
    }

    @Test
    fun engineDynamicallyExtendsWatchdogOnHalLowLightHintAndManagesAmbientSensorLifecycle() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val ambient = FakeAmbientLight(lux = 12f) // initially borderline normal
        val signals = mutableListOf<LowLightSignal>()
        val cfg = ConfigSnapshot(initialTimeoutMs = 2_500, multiFaceEnabled = false)
        val engine = AntiPeepEngine(
            backend = backend,
            scheduler = scheduler,
            configProvider = { cfg },
            logger = silentLogger,
            ambientLightProvider = ambient,
            lowLightObserver = { signals.add(it) },
        )
        val cb = RecordingCallback()
        val token = Any()

        assertFalse(ambient.isActive)
        engine.startSession(token, cb, userId = 0, opPackageName = TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        assertTrue(ambient.isActive)
        assertEquals(1, ambient.activeCalls)

        // Mid-attempt HAL reports FACE_ACQUIRED_TOO_DARK at +600ms -> watchdog extends to 3400ms
        scheduler.advanceBy(600L)
        backend.latest.listener.onLowLightHint(AntiPeepProtocol.FACE_ACQUIRED_TOO_DARK)
        scheduler.drainNow()
        assertTrue(signals.last().needsOwnerVerification)
        assertTrue(signals.last().halLowLightHint)

        // Advancing past normal 2500ms watchdog (to +2900ms total) MUST NOT cancel the attempt
        scheduler.advanceBy(2_300L)
        assertFalse("Low-light hint should have extended watchdog past 2500ms", backend.latest.canceled)

        // Owner matches at +2900ms -> immediately reveals & signals fill-light off
        backend.latest.listener.onSucceeded()
        scheduler.drainNow()
        assertEquals(listOf(1 to AntiPeepProtocol.VERDICT_OWNER_ALONE), cb.verdicts)
        assertFalse("Fill-light signal must clear immediately on owner verification", signals.last().needsOwnerVerification)

        // Canceling session unregisters ambient sensor immediately (0% standby drain)
        engine.cancelSession(token, TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        assertFalse(ambient.isActive)
        assertEquals(1, ambient.inactiveCalls)
        assertFalse(signals.last().active)
    }

    @Test
    fun engineSuppressesDarkFrameYuNetNoFaceRehideWhilePreservingMultiFaceImmediateHide() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val probe = FakeMultiFaceProbe()
        val ambient = FakeAmbientLight(lux = 1.0f)
        val cfg = ConfigSnapshot(
            multiFaceEnabled = true,
            multiFaceStrategy = MultiFaceStrategy.STRICT,
            recheckIntervalMs = 600,
            hideGraceMs = 1_200,
        )
        val engine = AntiPeepEngine(
            backend = backend,
            scheduler = scheduler,
            configProvider = { cfg },
            logger = silentLogger,
            multiFaceProbe = probe,
            ambientLightProvider = ambient,
        )
        val cb = RecordingCallback()
        val token = Any()

        engine.startSession(token, cb, userId = 0, opPackageName = TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()

        // Initial verification passes Stage 1 + Stage 2 where YuNet is pitch-dark blind (faceCount=0)
        backend.latest.listener.onSucceeded()
        scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_RELEASE_GAP_MS)
        assertEquals(1, probe.calls.size)
        assertTrue("Expected lowLightHint=true passed to Camera2 probe", probe.latest.lowLightHint)
        probe.latest.onResult(MultiFaceResult.SingleOrNoFace(faceCount = 0, meanY = 18f))
        scheduler.drainNow()
        assertEquals(listOf(1 to AntiPeepProtocol.VERDICT_OWNER_ALONE), cb.verdicts)

        // Recheck: Stage 1 confirms owner, Stage 2 still sees pitch-dark blind frame (meanY=18, faceCount=0)
        // Because YuNet has NEVER seen a face under this lighting, MUST NOT trigger false re-hide!
        scheduler.advanceBy(AntiPeepProtocol.RECHECK_NO_FACE_FAST_POLL_MS)
        backend.latest.listener.onSucceeded()
        scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_RELEASE_GAP_MS)
        probe.latest.onResult(MultiFaceResult.SingleOrNoFace(faceCount = 0, meanY = 18f))
        scheduler.drainNow()
        assertEquals("Dark YuNet no-face (never saw face) must not cause false re-hide", 1, cb.verdicts.size)

        // Next recheck: bystander detected (>= 2 faces) in dark room -> STILL hides immediately!
        scheduler.advanceBy(600L)
        backend.latest.listener.onSucceeded()
        scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_RELEASE_GAP_MS)
        probe.latest.onResult(MultiFaceResult.MultiFaceDetected(faceCount = 2))
        scheduler.drainNow()
        assertEquals(2, cb.verdicts.size)
        assertEquals(2 to AntiPeepProtocol.VERDICT_MULTI_FACE, cb.verdicts.last())

        // Verify bright-light frame with faceCount=0 still triggers normal re-hide after grace expires
        ambient.lux = 120f
        assertNotNull(probe.latest)
        assertFalse(LowLightPolicy.shouldSuppressDarkNoFaceRehide(frameMeanY = 95f, ambientLux = 120f, recentLowLightHint = false))
    }

    @Test
    fun concentricRoundedCornerGeometryMatchesPhysicalDisplayRadiiWithoutSeamsOrOverlap() {
        // Xiaomi 12S real display metrics: 1080x2400, 24dp = 66px, top R=120px, bottom R=111px
        val xiaomi12s = LowLightFillLightPolicy.computeHaloFrameGeometry(
            widthPx = 1080,
            heightPx = 2400,
            bandPx = 66f,
            physicalCorners = LowLightFillLightPolicy.HaloCornerRadii(
                topLeft = 120f,
                topRight = 120f,
                bottomLeft = 111f,
                bottomRight = 111f,
            ),
        )
        assertEquals(66f, xiaomi12s.bandPx, 0.01f)
        assertEquals(120f, xiaomi12s.topLeftExtent, 0.01f)
        assertEquals(120f, xiaomi12s.topRightExtent, 0.01f)
        assertEquals(111f, xiaomi12s.bottomLeftExtent, 0.01f)
        assertEquals(111f, xiaomi12s.bottomRightExtent, 0.01f)
        assertEquals(54f / 120f, xiaomi12s.innerStop(xiaomi12s.topLeftExtent), 0.001f)
        assertEquals(45f / 111f, xiaomi12s.innerStop(xiaomi12s.bottomLeftExtent), 0.001f)

        // Flat / zero-radius display cleanly degrades to cornerExtent = bandPx, innerStop = 0
        val flat = LowLightFillLightPolicy.computeHaloFrameGeometry(
            widthPx = 1080,
            heightPx = 2400,
            bandPx = 66f,
            physicalCorners = LowLightFillLightPolicy.HaloCornerRadii(0f, 0f, 0f, 0f),
        )
        assertEquals(66f, flat.topLeftExtent, 0.01f)
        assertEquals(0f, flat.innerStop(flat.topLeftExtent), 0.001f)

        // Wide halo exceeding screen corner radius (50dp = 137.5px > 120px) stays seam-free
        val wide = LowLightFillLightPolicy.computeHaloFrameGeometry(
            widthPx = 1080,
            heightPx = 2400,
            bandPx = 137.5f,
            physicalCorners = LowLightFillLightPolicy.HaloCornerRadii(120f, 120f, 111f, 111f),
        )
        assertEquals(137.5f, wide.topLeftExtent, 0.01f)
        assertEquals(0f, wide.innerStop(wide.topLeftExtent), 0.001f)

        // Tiny screen guard prevents opposite corner overlap
        val tiny = LowLightFillLightPolicy.computeHaloFrameGeometry(
            widthPx = 200,
            heightPx = 200,
            bandPx = 40f,
            physicalCorners = LowLightFillLightPolicy.HaloCornerRadii(120f, 120f, 120f, 120f),
        )
        assertTrue(tiny.topLeftExtent + tiny.topRightExtent <= 200.01f)
        assertTrue(tiny.topLeftExtent + tiny.bottomLeftExtent <= 200.01f)
    }

    @Test
    fun crossDeviceBrightnessNormalizationAndPerceptualRampUpDownAvoidDipsAndJumps() {
        // Xiaomi 12S HBM display (hbmTransitionPoint = 0.499938):
        // Afternoon log raw 0.08050886 maps to ~15.95% override space (eliminates 50% dip!)
        val normAfternoon = LowLightFillLightPolicy.normalizeHardwareBrightnessToOverride01(
            rawBrightness = 0.08050886f,
            brightnessMin = 9.15639E-4f,
            brightnessMax = 0.499938f,
            hbmTransitionPoint = 0.499938f,
        )
        assertNotNull(normAfternoon)
        assertEquals(0.1595f, normAfternoon!!, 0.002f)

        // Pitch-dark 5:18 AM raw 0.0017565549 maps to ~0.001685 -> seamless 2-nit floor 0.002f
        val normDark = LowLightFillLightPolicy.normalizeHardwareBrightnessToOverride01(
            rawBrightness = 0.0017565549f,
            brightnessMin = 9.15639E-4f,
            brightnessMax = 0.499938f,
            hbmTransitionPoint = 0.499938f,
        )
        assertNotNull(normDark)
        assertTrue("Expected pitch-dark normalized < 0.003, got $normDark", normDark!! < 0.003f)

        // High-peak HBM flagship (hbmTransitionPoint = 0.35)
        val normHighPeak = LowLightFillLightPolicy.normalizeHardwareBrightnessToOverride01(
            rawBrightness = 0.1755f,
            brightnessMin = 0.001f,
            brightnessMax = 1.0f,
            hbmTransitionPoint = 0.35f,
        )
        assertNotNull(normHighPeak)
        assertEquals(0.50f, normHighPeak!!, 0.005f)

        // Perceptual Gamma 2.2 onset from 0.002 -> 0.40 is ultra-gentle at p=0.25 (< 0.03) and exact at p=1.0
        val early = LowLightFillLightPolicy.computeRampBrightness(0.002f, 0.40f, 0.25f)
        val mid = LowLightFillLightPolicy.computeRampBrightness(0.002f, 0.40f, 0.50f)
        val end = LowLightFillLightPolicy.computeRampBrightness(0.002f, 0.40f, 1.0f)
        assertTrue("Perceptual onset should be ultra-gentle (< 0.03), got $early", early < 0.03f)
        assertTrue(early < mid && mid < end)
        assertEquals(0.40f, end, 0.0001f)

        // Perceptual smooth ramp-down glides cleanly from 0.20 -> 0.002 without sudden snap
        val d0 = LowLightFillLightPolicy.computeRampDownBrightness(0.20f, 0.002f, 0f)
        val d50 = LowLightFillLightPolicy.computeRampDownBrightness(0.20f, 0.002f, 0.5f)
        val d100 = LowLightFillLightPolicy.computeRampDownBrightness(0.20f, 0.002f, 1f)
        assertEquals(0.20f, d0, 0.0001f)
        assertTrue(d0 > d50 && d50 > d100)
        assertEquals(0.002f, d100, 0.0001f)
    }

    @Test
    fun scheme3BSustainingHoldPolicyAndEngineStage1FreezeLifecycleWorkEndToEnd() {
        // Policy sustaining brightness bounds
        assertEquals(0.14f, LowLightFillLightPolicy.computeSustainingHoldBrightness(0.14f, 0.40f, 0.002f), 0.001f)
        assertEquals(0.20f, LowLightFillLightPolicy.computeSustainingHoldBrightness(0.20f, 0.40f, 0.002f), 0.001f)
        assertEquals(0.238f, LowLightFillLightPolicy.computeSustainingHoldBrightness(0.28f, 0.40f, 0.002f), 0.001f)
        assertEquals(0.30f, LowLightFillLightPolicy.computeSustainingHoldBrightness(0.50f, 0.80f, 0.002f), 0.001f)
        assertEquals(
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE,
            LowLightFillLightPolicy.computeSustainingHoldBrightness(0.20f, 0.40f, 0.25f),
            0.001f,
        )
        assertEquals(59, LowLightFillLightPolicy.computeSustainingHaloAlpha(169))
        assertEquals(0, LowLightFillLightPolicy.computeSustainingHaloAlpha(0))
        assertEquals(1_000L, AntiPeepProtocol.LOW_LIGHT_RECHECK_TIMEOUT_MS)

        // Engine emits ownerMatchedAwaitingMultiFace on Stage 1 match, verifiedGuardingActive on
        // Stage 2 pass, and clears verifiedGuardingActive immediately on peeper detection.
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val probe = FakeMultiFaceProbe()
        val ambient = FakeAmbientLight(lux = 0.0f)
        val signals = mutableListOf<LowLightSignal>()
        val cfg = ConfigSnapshot(
            multiFaceEnabled = true,
            multiFaceStrategy = MultiFaceStrategy.STRICT,
            recheckIntervalMs = 600,
        )
        val engine = AntiPeepEngine(
            backend = backend,
            scheduler = scheduler,
            configProvider = { cfg },
            logger = silentLogger,
            multiFaceProbe = probe,
            ambientLightProvider = ambient,
            lowLightObserver = { signals.add(it) },
        )
        val cb = RecordingCallback()
        val token = Any()

        engine.startSession(token, cb, userId = 0, opPackageName = TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        assertTrue(signals.last().needsOwnerVerification)
        assertFalse(signals.last().ownerMatchedAwaitingMultiFace)
        assertFalse(signals.last().verifiedGuardingActive)

        // Stage 1 succeeds -> MUST immediately signal freeze (ownerMatchedAwaitingMultiFace = true)
        backend.latest.listener.onSucceeded()
        scheduler.drainNow()
        assertTrue("Stage 1 match must freeze fill-light ramp for Stage 2", signals.last().ownerMatchedAwaitingMultiFace)
        assertTrue(signals.last().needsOwnerVerification)
        assertFalse(signals.last().verifiedGuardingActive)

        // Stage 2 YuNet confirms single owner -> enters Scheme 3B verifiedGuardingActive = true
        scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_RELEASE_GAP_MS)
        probe.latest.onResult(MultiFaceResult.SingleOrNoFace(faceCount = 1, meanY = 38f))
        scheduler.drainNow()
        assertFalse(signals.last().ownerMatchedAwaitingMultiFace)
        assertFalse(signals.last().needsOwnerVerification)
        assertTrue("Verified active guarding session must enable Scheme 3B hold", signals.last().verifiedGuardingActive)

        // Subsequent recheck detects bystander (>= 2 faces) -> immediately clears verifiedGuardingActive
        scheduler.advanceBy(600L)
        backend.latest.listener.onSucceeded()
        scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_RELEASE_GAP_MS)
        probe.latest.onResult(MultiFaceResult.MultiFaceDetected(faceCount = 2))
        scheduler.drainNow()
        assertFalse("Bystander detection must immediately end Scheme 3B hold", signals.last().verifiedGuardingActive)
        assertTrue(signals.last().needsOwnerVerification)
    }

    @Test
    fun rapidFireMessagesExemptCleanSessionsReverseMidRampDownAndDimSmoothly() {
        // Cooldown split by session outcome
        assertFalse(
            LowLightFillLightPolicy.shouldApplyAutoCooldownOnDismiss(
                sessionVerifiedOwner = true,
                endedByFailureOrTimeout = false,
            )
        )
        assertTrue(
            LowLightFillLightPolicy.shouldApplyAutoCooldownOnDismiss(
                sessionVerifiedOwner = true,
                endedByFailureOrTimeout = true,
            )
        )
        assertTrue(
            LowLightFillLightPolicy.shouldApplyAutoCooldownOnDismiss(
                sessionVerifiedOwner = false,
                endedByFailureOrTimeout = false,
            )
        )

        // Mid-ramp-down reversal skips 350ms delay -> immediate SHOW_NOW when dark & not cooled down
        val bothCfg = ConfigSnapshot(
            masterEnabled = true,
            lowLightFillMode = LowLightFillMode.LOCKSCREEN_AND_HEADS_UP,
            lowLightFillMaxBrightness = 20,
        )
        assertEquals(
            FillLightAction.SHOW_NOW,
            LowLightFillLightPolicy.evaluate(
                config = bothCfg,
                activeScene = FillLightScene.HEADS_UP,
                needsOwnerVerification = true,
                interactive = true,
                ambientLux = 0.0f,
                halLowLightHint = false,
                cameraMeanY = null,
                manualRequest = false,
                currentlyShowing = false,
                nowMs = 20_000L,
                lastAutoEndedAtMs = 0L,
                lastManualEndedAtMs = 0L,
                delayElapsed = false,
                reversingRampDown = true,
            ),
        )
        // Bright room or active failure cooldown STILL blocks reversal
        assertEquals(
            FillLightAction.IGNORE,
            LowLightFillLightPolicy.evaluate(
                config = bothCfg,
                activeScene = FillLightScene.HEADS_UP,
                needsOwnerVerification = true,
                interactive = true,
                ambientLux = 30.0f,
                halLowLightHint = false,
                cameraMeanY = null,
                manualRequest = false,
                currentlyShowing = false,
                nowMs = 20_000L,
                lastAutoEndedAtMs = 0L,
                lastManualEndedAtMs = 0L,
                delayElapsed = false,
                reversingRampDown = true,
            ),
        )
        assertEquals(
            FillLightAction.IGNORE,
            LowLightFillLightPolicy.evaluate(
                config = bothCfg,
                activeScene = FillLightScene.HEADS_UP,
                needsOwnerVerification = true,
                interactive = true,
                ambientLux = 0.0f,
                halLowLightHint = false,
                cameraMeanY = null,
                manualRequest = false,
                currentlyShowing = false,
                nowMs = 22_000L,
                lastAutoEndedAtMs = 20_000L,
                lastManualEndedAtMs = 0L,
                delayElapsed = false,
                reversingRampDown = true,
            ),
        )

        // Continuous constant-perceptual-velocity duration scaling across every 1% cap (20%, 21%, 66%, 100%)
        assertEquals(2_400L, LowLightFillLightPolicy.MULTIFACE_FREEZE_EXTRA_WATCHDOG_MS)
        assertTrue(LowLightFillLightPolicy.MIN_BRIGHTNESS_UPDATE_DELTA <= 0.0005f)

        val dur20 = LowLightFillLightPolicy.computeRampUpDurationMs(0.002f, 0.20f)
        val dur21 = LowLightFillLightPolicy.computeRampUpDurationMs(0.002f, 0.21f)
        val dur65 = LowLightFillLightPolicy.computeRampUpDurationMs(0.002f, 0.65f)
        val dur66 = LowLightFillLightPolicy.computeRampUpDurationMs(0.002f, 0.66f)
        val dur100 = LowLightFillLightPolicy.computeRampUpDurationMs(0.002f, 1.00f)
        assertTrue("Expected strictly increasing continuous durations across every 1% step", dur20 < dur21 && dur21 < dur65 && dur65 < dur66 && dur66 < dur100)
        assertTrue("100% ramp duration should stay within 3200..3500ms, got $dur100", dur100 in 3_200L..3_500L)

        // Key invariant: at t = 1000ms, 20%, 21%, 66%, and 100% caps produce the IDENTICAL gentle brightness!
        val briAt1sCap20 = LowLightFillLightPolicy.computeRampBrightness(0.002f, 0.20f, 1_000f / dur20, dur20)
        val briAt1sCap21 = LowLightFillLightPolicy.computeRampBrightness(0.002f, 0.21f, 1_000f / dur21, dur21)
        val briAt1sCap66 = LowLightFillLightPolicy.computeRampBrightness(0.002f, 0.66f, 1_000f / dur66, dur66)
        val briAt1sCap100 = LowLightFillLightPolicy.computeRampBrightness(0.002f, 1.00f, 1_000f / dur100, dur100)
        assertEquals(briAt1sCap20, briAt1sCap21, 0.001f)
        assertEquals(briAt1sCap20, briAt1sCap66, 0.001f)
        assertEquals(briAt1sCap20, briAt1sCap100, 0.001f)

        // Mid-ramp-down reversal automatically gets a shorter continuous duration from 0.10 -> 0.20
        val revDur = LowLightFillLightPolicy.computeRampUpDurationMs(0.10f, 0.20f)
        assertTrue("Reversal duration ($revDur) should be shorter than full dark start ($dur20)", revDur < dur20)

        // Continuous ramp-down duration scales smoothly with drop span & stays gentle at p = 0.20
        val down14 = LowLightFillLightPolicy.computeRampDownDurationMs(0.14f, 0.002f)
        val down20 = LowLightFillLightPolicy.computeRampDownDurationMs(0.20f, 0.002f)
        val down66 = LowLightFillLightPolicy.computeRampDownDurationMs(0.66f, 0.002f)
        assertTrue("Ramp-down should scale continuously ($down14 < $down20 < $down66)", down14 < down20 && down20 < down66)
        val d20 = LowLightFillLightPolicy.computeRampDownBrightness(0.20f, 0.002f, 0.20f, down20)
        val d50 = LowLightFillLightPolicy.computeRampDownBrightness(0.20f, 0.002f, 0.50f, down20)
        val d80 = LowLightFillLightPolicy.computeRampDownBrightness(0.20f, 0.002f, 0.80f, down20)
        assertTrue("First 20% of trapezoidal ramp-down must stay gentle (> 0.13), got $d20", d20 > 0.13f)
        assertTrue(d20 > d50 && d50 > d80 && d80 > 0.002f)

        // Watchdog extends gracefully to 4800ms when user sets >65% high cap
        val highCapCfg = ConfigSnapshot(initialTimeoutMs = 2_500, lowLightFillMaxBrightness = 90)
        assertEquals(
            AntiPeepProtocol.LOW_LIGHT_HIGH_CAP_INITIAL_TIMEOUT_MS,
            LowLightPolicy.resolveWatchdogTimeoutMs(highCapCfg, isPresenceRecheck = false, isLowLight = true),
        )
    }

    @Test
    fun sessionObservedYuNetFaceAllowsPromptFaceAwayRehideUnderSustainingLight() {
        // Pure policy: once YuNet saw a face under current lighting, faceCount==0 is NOT suppressed
        assertTrue(
            LowLightPolicy.shouldSuppressDarkNoFaceRehide(
                frameMeanY = 9.4f,
                ambientLux = 0.0f,
                recentLowLightHint = true,
                sessionObservedYuNetFace = false,
            )
        )
        assertFalse(
            LowLightPolicy.shouldSuppressDarkNoFaceRehide(
                frameMeanY = 9.4f,
                ambientLux = 0.0f,
                recentLowLightHint = true,
                sessionObservedYuNetFace = true,
            )
        )

        // End-to-end engine simulation of Xiaomi 12S sustaining glow:
        // Initial verify sees face (meanY=15, faceCount=1), then user turns screen away
        // (meanY=9.4, faceCount=0) after hideGraceMs -> MUST re-hide immediately and clear guarding.
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val probe = FakeMultiFaceProbe()
        val ambient = FakeAmbientLight(lux = 0.0f)
        val signals = mutableListOf<LowLightSignal>()
        val cfg = ConfigSnapshot(
            multiFaceEnabled = true,
            multiFaceStrategy = MultiFaceStrategy.STRICT,
            recheckIntervalMs = 350,
            hideGraceMs = 900,
        )
        val engine = AntiPeepEngine(
            backend = backend,
            scheduler = scheduler,
            configProvider = { cfg },
            logger = silentLogger,
            multiFaceProbe = probe,
            ambientLightProvider = ambient,
            lowLightObserver = { signals.add(it) },
        )
        val cb = RecordingCallback()
        val token = Any()

        engine.startSession(token, cb, userId = 0, opPackageName = TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()

        // Initial reveal with YuNet seeing owner face (meanY = 15, faceCount = 1)
        backend.latest.listener.onSucceeded()
        scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_RELEASE_GAP_MS)
        probe.latest.onResult(MultiFaceResult.SingleOrNoFace(faceCount = 1, meanY = 15.0f))
        scheduler.drainNow()
        assertEquals(listOf(1 to AntiPeepProtocol.VERDICT_OWNER_ALONE), cb.verdicts)
        assertTrue(signals.last().verifiedGuardingActive)

        // Recheck runs 1000ms later (> hideGraceMs=900ms); owner turned screen away -> YuNet returns 0 faces
        scheduler.advanceBy(350L)
        scheduler.advanceBy(550L)
        backend.latest.listener.onSucceeded()
        scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_RELEASE_GAP_MS)
        probe.latest.onResult(MultiFaceResult.SingleOrNoFace(faceCount = 0, meanY = 9.4f))
        scheduler.drainNow()

        assertEquals(
            "Face-away after YuNet previously saw face must re-hide immediately instead of suppressing",
            listOf(
                1 to AntiPeepProtocol.VERDICT_OWNER_ALONE,
                0 to AntiPeepProtocol.VERDICT_NOT_OWNER,
            ),
            cb.verdicts,
        )
        assertFalse("Sustaining guard must drop immediately when owner looks away", signals.last().verifiedGuardingActive)
        assertTrue(signals.last().needsOwnerVerification)
    }

    @Test
    fun latePickupRampDownRescueWeberDeltaPrecisionAndSceneSustainCap() {
        // Peak plateau & initial dark watchdog staggered alignment
        assertEquals(1_300L, LowLightFillLightPolicy.RAMP_HOLD_BUFFER_MS)
        assertEquals(3_600L, LowLightFillLightPolicy.MAX_FILL_DURATION_MS)
        assertEquals(4_000L, AntiPeepProtocol.LOW_LIGHT_INITIAL_TIMEOUT_MS)

        // Late-pickup Stage 1 freeze rescues mid-ramp-down with safe usable illumination floor
        assertEquals(0.18f, LowLightFillLightPolicy.computeFreezeBrightnessOnMatch(0.18f, 0.40f, wasRampingDown = true), 0.0001f)
        assertEquals(
            LowLightFillLightPolicy.RAMP_DOWN_RESCUE_MIN_BRIGHTNESS,
            LowLightFillLightPolicy.computeFreezeBrightnessOnMatch(0.02f, 0.40f, wasRampingDown = true),
            0.0001f,
        )
        assertEquals(0.05f, LowLightFillLightPolicy.computeFreezeBrightnessOnMatch(0.02f, 0.05f, wasRampingDown = true), 0.0001f)
        // Normal ramp-up freeze keeps exact matched brightness without artificial boost
        assertEquals(0.04f, LowLightFillLightPolicy.computeFreezeBrightnessOnMatch(0.04f, 0.40f, wasRampingDown = false), 0.0001f)

        // Ultra-silky ramp-down: gentler than ramp-up, 16ms VSync cadence, Weber-law low-nit precision
        assertTrue(
            "Ramp-down perceptual speed must be gentler than ramp-up",
            LowLightFillLightPolicy.RAMP_DOWN_PERCEPTUAL_VELOCITY < LowLightFillLightPolicy.RAMP_UP_PERCEPTUAL_VELOCITY,
        )
        assertEquals(16L, LowLightFillLightPolicy.RAMP_STEP_INTERVAL_MS)
        val darkDelta = LowLightFillLightPolicy.computeEffectiveBrightnessUpdateDelta(0.002f)
        val midDelta = LowLightFillLightPolicy.computeEffectiveBrightnessUpdateDelta(0.020f)
        val brightDelta = LowLightFillLightPolicy.computeEffectiveBrightnessUpdateDelta(0.300f)
        assertEquals(LowLightFillLightPolicy.MIN_BRIGHTNESS_UPDATE_DELTA_FLOOR, darkDelta, 0.000001f)
        assertTrue("Expected finer dark delta ($darkDelta < $midDelta < $brightDelta)", darkDelta < midDelta && midDelta < brightDelta)
        assertEquals(LowLightFillLightPolicy.MIN_BRIGHTNESS_UPDATE_DELTA, brightDelta, 0.000001f)

        // Exact baseline landing below old 0.002f floor (Xiaomi 12S dark baseline = 0.001685f)
        val exactLand = LowLightFillLightPolicy.computeRampDownBrightness(0.20f, 0.001685f, 1.0f)
        assertEquals(0.001685f, exactLand, 0.000005f)
        val ultraDarkLand = LowLightFillLightPolicy.computeRampDownBrightness(0.20f, 0.000915f, 1.0f)
        assertEquals(0.000915f, ultraDarkLand, 0.000005f)

        // Scene-specific sustaining caps: lockscreen 5s finishes before ~8s HyperOS DIM; heads-up 8s
        assertEquals(5_000L, LowLightFillLightPolicy.resolveMaxSustainDurationMs(FillLightScene.LOCKSCREEN))
        assertEquals(8_000L, LowLightFillLightPolicy.resolveMaxSustainDurationMs(FillLightScene.HEADS_UP))
        val worstLockRampDown = LowLightFillLightPolicy.computeRampDownDurationMs(
            LowLightFillLightPolicy.SUSTAIN_HARD_MAX_CAP,
            0.001685f,
        )
        assertTrue(
            "Lockscreen sustain (5000ms) + max ramp-down ($worstLockRampDown ms) must finish before ~7.8s HyperOS DIM",
            5_000L + worstLockRampDown < 7_800L,
        )
    }
}
