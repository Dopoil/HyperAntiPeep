package io.github.hyperantipeep.xposed.engine

import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.MultiFaceStrategy
import io.github.hyperantipeep.config.TargetScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.PriorityQueue

class AntiPeepEngineTest {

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
                if (!next.canceled) {
                    next.action()
                }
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
        override var isTeeSecureCamera: Boolean = false
        var interactive: Boolean = true
        val enrolledUsers = mutableSetOf(0)
        var xspaceFallsBackToOwner: Boolean = true

        data class AttemptCall(
            val userId: Int,
            val listener: FaceAuthListener,
            var canceled: Boolean = false,
        )

        val attempts = mutableListOf<AttemptCall>()

        override fun hasEnrolledFaces(userId: Int): Boolean {
            if (userId in enrolledUsers) return true
            if (userId == AntiPeepProtocol.XSPACE_USER_ID && xspaceFallsBackToOwner) {
                return 0 in enrolledUsers
            }
            return false
        }

        override fun resolveEffectiveUserId(requestedUserId: Int): Int {
            if (requestedUserId == AntiPeepProtocol.XSPACE_USER_ID &&
                requestedUserId !in enrolledUsers &&
                xspaceFallsBackToOwner &&
                0 in enrolledUsers
            ) {
                return 0
            }
            return requestedUserId
        }

        override fun isInteractive(): Boolean = interactive

        override fun authenticate(userId: Int, listener: FaceAuthListener): CancelHandle {
            val call = AttemptCall(userId, listener)
            attempts.add(call)
            return object : CancelHandle {
                override val isCanceled: Boolean get() = call.canceled
                override fun cancel() {
                    call.canceled = true
                }
            }
        }

        val latest: AttemptCall get() = attempts.last()
    }

    private class FakeMultiFaceProbe : MultiFaceProbe {
        var supported: Boolean = true

        data class ProbeCall(
            val onResult: (MultiFaceResult) -> Unit,
            var canceled: Boolean = false,
        )

        val probes = mutableListOf<ProbeCall>()

        override fun isSupported(): Boolean = supported

        override fun probe(onResult: (MultiFaceResult) -> Unit): CancelHandle {
            val call = ProbeCall(onResult)
            probes.add(call)
            return object : CancelHandle {
                override val isCanceled: Boolean get() = call.canceled
                override fun cancel() {
                    call.canceled = true
                }
            }
        }

        val latest: ProbeCall get() = probes.last()
    }

    private class RecordingCallback(var alive: Boolean = true) : AntiPeepClientCallback {
        data class VerdictEvent(val faceCount: Int, val verdict: Int, val extra: Int)

        val verdicts = mutableListOf<VerdictEvent>()
        val errors = mutableListOf<Int>()
        var deathCallback: (() -> Unit)? = null
        var unlinked: Boolean = false

        override fun onVerdict(faceCount: Int, verdict: Int, flags: Int): Boolean {
            if (!alive) return false
            verdicts.add(VerdictEvent(faceCount, verdict, flags))
            return true
        }

        override fun onError(errorCode: Int): Boolean {
            if (!alive) return false
            errors.add(errorCode)
            return true
        }

        override fun attachDeathRecipient(onDied: () -> Unit): (() -> Unit)? {
            if (!alive) return null
            deathCallback = onDied
            return { unlinked = true }
        }
    }

    private val silentLogger = object : EngineLogger {
        override fun d(msg: String) = Unit
        override fun i(msg: String) = Unit
        override fun w(msg: String) = Unit
    }

    @Test
    fun ownerVerifiedThenAbsenceRespectsGraceAndFullTimeoutBypassesGrace() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val config = ConfigSnapshot(
            recheckIntervalMs = 600,
            backoffMaxMs = 1000,
            hideGraceMs = 1200,
            initialTimeoutMs = 2500,
            multiFaceEnabled = false,
        )
        val engine = AntiPeepEngine(backend, scheduler, { config }, silentLogger)
        val cb = RecordingCallback()
        val token = Any()

        engine.startSession(token, cb, userId = 0, opPackageName = TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        assertEquals(1, backend.attempts.size)

        // Owner matches -> VERDICT_OWNER_ALONE
        backend.latest.listener.onSucceeded()
        scheduler.drainNow()
        assertEquals(1, cb.verdicts.size)
        assertEquals(AntiPeepProtocol.VERDICT_OWNER_ALONE, cb.verdicts.last().verdict)
        assertEquals(1, cb.verdicts.last().faceCount)

        // Recheck triggers at +600ms; single face_not_matched within 1200ms hideGraceMs does NOT hide yet
        scheduler.advanceBy(600)
        assertEquals(2, backend.attempts.size)
        backend.latest.listener.onFailed()
        scheduler.drainNow()
        assertEquals(1, cb.verdicts.size)

        // Next retry at +200ms (still at +800ms < 1200ms); watchdog full timeout (680ms on presence recheck)
        // MUST bypass grace and hide immediately!
        scheduler.advanceBy(200)
        assertEquals(3, backend.attempts.size)
        scheduler.advanceBy(AntiPeepProtocol.RECHECK_ATTEMPT_TIMEOUT_MS)
        assertTrue(backend.attempts[2].canceled)
        assertEquals(2, cb.verdicts.size)
        assertEquals(AntiPeepProtocol.VERDICT_NOT_OWNER, cb.verdicts.last().verdict)
        assertEquals(0, cb.verdicts.last().faceCount)
    }

    @Test
    fun hyperOsMultiFaceAcquiredHintHidesImmediately() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val probe = FakeMultiFaceProbe()
        val config = ConfigSnapshot(
            multiFaceEnabled = true,
            multiFaceStrategy = MultiFaceStrategy.FAST_OPTIMISTIC,
        )
        val engine = AntiPeepEngine(backend, scheduler, { config }, silentLogger, probe)
        val cb = RecordingCallback()
        val token = Any()

        engine.startSession(token, cb, userId = 0, opPackageName = TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()

        // HyperOS MiuiFaceService delivers MG_UNLOCK_FACE_MULTI (27) mid-auth (both
        // onAuthenticationHelp(27) and onAuthenticationAcquired(27) may fire on the same attempt)
        backend.latest.listener.onMultiFaceHint()
        backend.latest.listener.onMultiFaceHint()
        scheduler.drainNow()
        assertEquals(1, cb.verdicts.size)
        assertEquals(AntiPeepProtocol.VERDICT_MULTI_FACE, cb.verdicts.last().verdict)
        assertEquals(2, cb.verdicts.last().faceCount)

        // Even if MiuiFaceService subsequently returns onSucceeded, FAST_OPTIMISTIC must NOT
        // optimistically reveal because multi-face hint was observed on this attempt.
        backend.latest.listener.onSucceeded()
        scheduler.drainNow()
        assertEquals(1, cb.verdicts.size)

        // Camera2 probe fires after release gap
        scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_RELEASE_GAP_MS)
        assertEquals(1, probe.probes.size)
        probe.latest.onResult(MultiFaceResult.SingleOrNoFace(1))
        scheduler.drainNow()
        assertEquals(2, cb.verdicts.size)
        assertEquals(AntiPeepProtocol.VERDICT_OWNER_ALONE, cb.verdicts.last().verdict)
    }

    @Test
    fun multiFaceStrictVsFastOptimisticStrategies() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val probe = FakeMultiFaceProbe()
        var config = ConfigSnapshot(
            multiFaceEnabled = true,
            multiFaceStrategy = MultiFaceStrategy.STRICT,
        )
        val engine = AntiPeepEngine(backend, scheduler, { config }, silentLogger, probe)
        val cb = RecordingCallback()
        val token = Any()

        // STRICT: no optimistic reveal before multi-face probe finishes
        engine.startSession(token, cb, 0, TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        backend.latest.listener.onSucceeded()
        scheduler.drainNow()
        assertEquals(0, cb.verdicts.size)

        scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_RELEASE_GAP_MS)
        assertEquals(1, probe.probes.size)
        probe.latest.onResult(MultiFaceResult.MultiFaceDetected(2))
        scheduler.drainNow()
        assertEquals(1, cb.verdicts.size)
        assertEquals(AntiPeepProtocol.VERDICT_MULTI_FACE, cb.verdicts.last().verdict)
        assertEquals(2, cb.verdicts.last().faceCount)

        engine.cancelSession(token)
        scheduler.drainNow()

        // FAST_OPTIMISTIC after recent-peeper window expires: reveals optimistically on 2D match,
        // then hides immediately if Camera2 probe finds a bystander.
        scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_RECENT_PEEPER_WINDOW_MS + 100L)
        config = config.copy(multiFaceStrategy = MultiFaceStrategy.FAST_OPTIMISTIC)
        val cb2 = RecordingCallback()
        val token2 = Any()
        engine.startSession(token2, cb2, 0, TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        backend.latest.listener.onSucceeded()
        scheduler.drainNow()
        assertEquals(1, cb2.verdicts.size)
        assertEquals(AntiPeepProtocol.VERDICT_OWNER_ALONE, cb2.verdicts.last().verdict)

        scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_RELEASE_GAP_MS)
        assertEquals(2, probe.probes.size)
        probe.latest.onResult(MultiFaceResult.MultiFaceDetected(3))
        scheduler.drainNow()
        assertEquals(2, cb2.verdicts.size)
        assertEquals(AntiPeepProtocol.VERDICT_MULTI_FACE, cb2.verdicts.last().verdict)
        assertEquals(3, cb2.verdicts.last().faceCount)
    }

    @Test
    fun multiFaceCameraBusyRetriesUpToMaxThenCoolsDown() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val probe = FakeMultiFaceProbe()
        val config = ConfigSnapshot(
            multiFaceEnabled = true,
            multiFaceStrategy = MultiFaceStrategy.STRICT,
            recheckIntervalMs = 600,
        )
        val engine = AntiPeepEngine(backend, scheduler, { config }, silentLogger, probe)
        val cb = RecordingCallback()
        val token = Any()

        engine.startSession(token, cb, 0, TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        backend.latest.listener.onSucceeded()
        scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_RELEASE_GAP_MS)
        assertEquals(1, probe.probes.size)

        // Up to MULTI_FACE_MAX_BUSY_RETRIES (3) busy errors retry without falling back
        repeat(AntiPeepProtocol.MULTI_FACE_MAX_BUSY_RETRIES) { idx ->
            probe.latest.onResult(MultiFaceResult.Unavailable("camera_in_use", isRetryableBusy = true))
            scheduler.drainNow()
            assertEquals(0, cb.verdicts.size)
            scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_CAMERA_BUSY_RETRY_DELAY_MS)
            assertEquals(idx + 2, probe.probes.size)
        }

        // Next busy error exceeds max retries -> graceful fallback to 2D owner verdict + 10s cooldown
        probe.latest.onResult(MultiFaceResult.Unavailable("camera_in_use", isRetryableBusy = true))
        scheduler.drainNow()
        assertEquals(1, cb.verdicts.size)
        assertEquals(AntiPeepProtocol.VERDICT_OWNER_ALONE, cb.verdicts.last().verdict)

        // Next recheck inside cooldown skips Camera2 probe
        val probeCountBeforeCooldown = probe.probes.size
        scheduler.advanceBy(600)
        assertEquals(2, backend.attempts.size)
        backend.latest.listener.onSucceeded()
        scheduler.advanceBy(200)
        assertEquals(probeCountBeforeCooldown, probe.probes.size)
    }

    @Test
    fun multiFaceProbeUsesTeeReleaseGapAndRecoversOnThirdBusyRetry() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend().apply { isTeeSecureCamera = true }
        val probe = FakeMultiFaceProbe()
        val config = ConfigSnapshot(
            multiFaceEnabled = true,
            multiFaceStrategy = MultiFaceStrategy.STRICT,
        )
        val engine = AntiPeepEngine(backend, scheduler, { config }, silentLogger, probe)
        val cb = RecordingCallback()

        engine.startSession(Any(), cb, 0, TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        backend.latest.listener.onSucceeded()
        scheduler.drainNow()

        // TEE secure camera waits MULTI_FACE_TEE_RELEASE_GAP_MS (320ms), not 100ms
        scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_TEE_RELEASE_GAP_MS - 1L)
        assertEquals(0, probe.probes.size)
        scheduler.advanceBy(1L)
        assertEquals(1, probe.probes.size)

        // Busy twice, then succeeds on 3rd attempt and detects peeper
        repeat(2) { idx ->
            probe.latest.onResult(MultiFaceResult.Unavailable("camera_device_error_1", isRetryableBusy = true))
            scheduler.drainNow()
            scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_CAMERA_BUSY_RETRY_DELAY_MS)
            assertEquals(idx + 2, probe.probes.size)
        }
        probe.latest.onResult(MultiFaceResult.MultiFaceDetected(2))
        scheduler.drainNow()
        assertEquals(AntiPeepProtocol.VERDICT_MULTI_FACE, cb.verdicts.last().verdict)
        assertEquals(2, cb.verdicts.last().faceCount)
    }

    @Test
    fun miuiFaceBusyAndPreemptionErrorsYieldAfterThreshold() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val config = ConfigSnapshot(backoffMaxMs = 1000, multiFaceEnabled = false)
        val engine = AntiPeepEngine(backend, scheduler, { config }, silentLogger)
        val cb = RecordingCallback()
        val token = Any()

        engine.startSession(token, cb, 0, TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()

        // 3 external preemptions (MIUI_FACE_ERROR_SERVICE_BUSY / MIUI_FACE_ERROR_CANCELED) back off and retry
        repeat(AntiPeepProtocol.MAX_EXTERNAL_PREEMPTIONS) { idx ->
            val errCode = if (idx % 2 == 0) {
                AntiPeepProtocol.MIUI_FACE_ERROR_SERVICE_BUSY
            } else {
                AntiPeepProtocol.MIUI_FACE_ERROR_CANCELED
            }
            backend.latest.listener.onError(errCode, "busy")
            scheduler.drainNow()
            assertTrue(cb.errors.isEmpty())
            scheduler.advanceBy(AntiPeepProtocol.MIN_PREEMPT_COOLDOWN_MS)
        }
        assertEquals(AntiPeepProtocol.MAX_EXTERNAL_PREEMPTIONS + 1, backend.attempts.size)

        // 4th preemption exceeds MAX_EXTERNAL_PREEMPTIONS -> yields with ERROR_PREEMPTED
        backend.latest.listener.onError(AntiPeepProtocol.MIUI_FACE_ERROR_SERVICE_BUSY, "still busy")
        scheduler.drainNow()
        assertEquals(listOf(AntiPeepProtocol.ERROR_PREEMPTED), cb.errors)
    }

    @Test
    fun miuiFaceTimeoutTriggersHideAndXSpaceFallsBackToOwnerUser() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val config = ConfigSnapshot(multiFaceEnabled = false)
        val engine = AntiPeepEngine(backend, scheduler, { config }, silentLogger)
        val cb = RecordingCallback()
        val token = Any()

        // Dual App notification arrives under XSpace userId = 999
        engine.startSession(token, cb, AntiPeepProtocol.XSPACE_USER_ID, TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        assertEquals(1, backend.attempts.size)
        assertEquals(0, backend.latest.userId)

        // MIUI_FACE_ERROR_TIMEOUT (2003) treated as non-fatal timeout -> hides immediately
        backend.latest.listener.onError(AntiPeepProtocol.MIUI_FACE_ERROR_TIMEOUT, "timeout")
        scheduler.drainNow()
        assertEquals(1, cb.verdicts.size)
        assertEquals(AntiPeepProtocol.VERDICT_NOT_OWNER, cb.verdicts.last().verdict)
        assertTrue(cb.errors.isEmpty())
    }

    @Test
    fun screenOffAndConfigDisableStopEngineCleanly() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        var config = ConfigSnapshot(masterEnabled = true, headsCallEnabled = true, multiFaceEnabled = false)
        val engine = AntiPeepEngine(backend, scheduler, { config }, silentLogger)

        // Disabled caller bypassed immediately with VERDICT_OWNER_ALONE
        config = config.copy(headsCallEnabled = false)
        val cbDisabled = RecordingCallback()
        engine.startSession(Any(), cbDisabled, 0, TargetScope.INCALL_UI.packageName)
        scheduler.drainNow()
        assertEquals(0, backend.attempts.size)
        assertEquals(AntiPeepProtocol.VERDICT_OWNER_ALONE, cbDisabled.verdicts.single().verdict)

        // Live master disable releases active SystemUI session
        config = config.copy(headsCallEnabled = true)
        val cbLive = RecordingCallback()
        val token = Any()
        engine.startSession(token, cbLive, 0, TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        assertEquals(1, backend.attempts.size)
        config = config.copy(masterEnabled = false)
        engine.onConfigChanged(config)
        scheduler.drainNow()
        assertTrue(backend.latest.canceled)
        assertEquals(AntiPeepProtocol.VERDICT_OWNER_ALONE, cbLive.verdicts.single().verdict)

        // Screen off immediately rejects new session with ERROR_CANCELED
        config = config.copy(masterEnabled = true)
        backend.interactive = false
        val cbOff = RecordingCallback()
        engine.startSession(Any(), cbOff, 0, TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        assertEquals(listOf(AntiPeepProtocol.ERROR_CANCELED), cbOff.errors)
    }

    @Test
    fun fatalFaceLockoutAbortsSessionWithHwError() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val engine = AntiPeepEngine(backend, scheduler, { ConfigSnapshot() }, silentLogger)
        val cb = RecordingCallback()

        engine.startSession(Any(), cb, 0, TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        backend.latest.listener.onError(AntiPeepProtocol.FACE_ERROR_LOCKOUT, "locked out")
        scheduler.drainNow()

        assertEquals(listOf(AntiPeepProtocol.ERROR_HW_UNAVAILABLE), cb.errors)
        assertTrue(cb.unlinked)
    }

    @Test
    fun multiFaceZeroFaceOnRecheckTriggersAbsenceHideWithoutRefreshingSuccess() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val probe = FakeMultiFaceProbe()
        val config = ConfigSnapshot(
            multiFaceEnabled = true,
            multiFaceStrategy = MultiFaceStrategy.STRICT,
            recheckIntervalMs = 600,
            hideGraceMs = 500,
        )
        val engine = AntiPeepEngine(backend, scheduler, { config }, silentLogger, probe)
        val cb = RecordingCallback()
        val token = Any()

        engine.startSession(token, cb, 0, TargetScope.INCALL_UI.packageName)
        scheduler.drainNow()
        backend.latest.listener.onSucceeded()
        scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_RELEASE_GAP_MS)
        probe.latest.onResult(MultiFaceResult.SingleOrNoFace(1))
        scheduler.drainNow()
        assertEquals(AntiPeepProtocol.VERDICT_OWNER_ALONE, cb.verdicts.last().verdict)

        // Advance past hideGraceMs and trigger recheck; owner leaves before multi-face probe finishes
        scheduler.advanceBy(600L)
        backend.latest.listener.onSucceeded()
        scheduler.advanceBy(AntiPeepProtocol.MULTI_FACE_RELEASE_GAP_MS)
        probe.latest.onResult(MultiFaceResult.SingleOrNoFace(0))
        scheduler.drainNow()

        assertEquals(AntiPeepProtocol.VERDICT_NOT_OWNER, cb.verdicts.last().verdict)
        assertEquals(0, cb.verdicts.last().faceCount)
    }

    @Test
    fun fastOptimisticRevealsImmediatelyWhenRecoveringFromOwnerAbsence() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val probe = FakeMultiFaceProbe()
        val config = ConfigSnapshot(
            multiFaceEnabled = true,
            multiFaceStrategy = MultiFaceStrategy.FAST_OPTIMISTIC,
        )
        val engine = AntiPeepEngine(backend, scheduler, { config }, silentLogger, probe)
        val cb = RecordingCallback()
        val token = Any()

        engine.startSession(token, cb, 0, TargetScope.INCALL_UI.packageName)
        scheduler.drainNow()
        // Initial attempt fails because owner hasn't looked yet -> HIDDEN (not multi-face)
        backend.latest.listener.onFailed()
        scheduler.drainNow()
        assertEquals(AntiPeepProtocol.VERDICT_NOT_OWNER, cb.verdicts.last().verdict)

        // Owner looks at camera on next attempt -> FAST_OPTIMISTIC should reveal immediately on 2D match
        scheduler.advanceBy(200L)
        backend.latest.listener.onSucceeded()
        scheduler.drainNow()
        assertEquals(AntiPeepProtocol.VERDICT_OWNER_ALONE, cb.verdicts.last().verdict)
    }

    @Test
    fun watchdogSelfCancelEnforcesTeardownCooldownFloorBeforeRetry() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val config = ConfigSnapshot(
            initialTimeoutMs = 2500,
            backoffMaxMs = 400, // even below SELF_CANCEL_RETRY_FLOOR_MS, hardware teardown floor must hold
            multiFaceEnabled = false,
        )
        val engine = AntiPeepEngine(backend, scheduler, { config }, silentLogger)
        val cb = RecordingCallback()

        engine.startSession(Any(), cb, 0, TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        assertEquals(1, backend.attempts.size)

        // Watchdog fires at +2500ms -> cancels attempt #1 and reports VERDICT_NOT_OWNER (stays hidden)
        scheduler.advanceBy(2500L)
        assertTrue(backend.attempts[0].canceled)
        assertEquals(AntiPeepProtocol.VERDICT_NOT_OWNER, cb.verdicts.last().verdict)
        assertTrue(cb.errors.isEmpty())

        // At +150ms (old buggy retry timing) and +449ms, attempt #2 must NOT have started yet
        scheduler.advanceBy(AntiPeepProtocol.SELF_CANCEL_RETRY_FLOOR_MS - 1L)
        assertEquals(1, backend.attempts.size)

        // At +450ms, attempt #2 starts cleanly after TEE secure camera disconnect finishes
        scheduler.advanceBy(1L)
        assertEquals(2, backend.attempts.size)
        backend.latest.listener.onSucceeded()
        scheduler.drainNow()
        assertEquals(AntiPeepProtocol.VERDICT_OWNER_ALONE, cb.verdicts.last().verdict)
    }

    @Test
    fun rapidSessionCancelAndRestartRespectsRemainingTeardownCooldown() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val config = ConfigSnapshot(multiFaceEnabled = false)
        val engine = AntiPeepEngine(backend, scheduler, { config }, silentLogger)

        val token1 = Any()
        val cb1 = RecordingCallback()
        engine.startSession(token1, cb1, 0, TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        assertEquals(1, backend.attempts.size)

        // Banner #1 dismissed while attempt #1 is still in-flight -> cancels attempt #1
        scheduler.advanceBy(500L)
        engine.cancelSession(token1, "dismissed")
        scheduler.drainNow()
        assertTrue(backend.attempts[0].canceled)

        // Banner #2 arrives only 100ms later -> must defer remaining 350ms before opening camera again
        scheduler.advanceBy(100L)
        val cb2 = RecordingCallback()
        engine.startSession(Any(), cb2, 0, TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        assertEquals(1, backend.attempts.size)

        scheduler.advanceBy(AntiPeepProtocol.SELF_CANCEL_RETRY_FLOOR_MS - 101L)
        assertEquals(1, backend.attempts.size)

        scheduler.advanceBy(1L)
        assertEquals(2, backend.attempts.size)
    }

    @Test
    fun transientHwUnavailableRetriesWithoutFailOpenThenRecoversOrEscalates() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend()
        val config = ConfigSnapshot(multiFaceEnabled = false)
        val engine = AntiPeepEngine(backend, scheduler, { config }, silentLogger)
        val cb = RecordingCallback()

        engine.startSession(Any(), cb, 0, TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        assertEquals(1, backend.attempts.size)

        // 3 consecutive FACE_ERROR_HW_UNAVAILABLE (1) -> retry with backoff, NO error/fail-open emitted
        repeat(AntiPeepProtocol.MAX_TRANSIENT_HW_UNAVAILABLE) { idx ->
            val expectedDelay = AntiPeepProtocol.computeHwUnavailableRetryDelayMs(idx + 1)
            backend.latest.listener.onError(AntiPeepProtocol.FACE_ERROR_HW_UNAVAILABLE, "camera mutex busy")
            scheduler.drainNow()
            assertTrue("Must not fail-open on transient attempt ${idx + 1}", cb.errors.isEmpty())
            assertTrue("Must remain hidden with no reveal verdict", cb.verdicts.isEmpty())
            scheduler.advanceBy(expectedDelay - 1L)
            assertEquals(idx + 1, backend.attempts.size)
            scheduler.advanceBy(1L)
            assertEquals(idx + 2, backend.attempts.size)
        }

        // Recovery on 4th attempt clears transient counter and reveals normally
        backend.latest.listener.onSucceeded()
        scheduler.drainNow()
        assertEquals(AntiPeepProtocol.VERDICT_OWNER_ALONE, cb.verdicts.last().verdict)
        assertTrue(cb.errors.isEmpty())

        // Now simulate persistent hardware failure on the next scheduled recheck:
        // 3 transient error=1 retries + 4th error=1 escalates to ERROR_HW_UNAVAILABLE
        scheduler.advanceBy(config.recheckIntervalMs.toLong())
        assertEquals(5, backend.attempts.size)
        repeat(AntiPeepProtocol.MAX_TRANSIENT_HW_UNAVAILABLE) { idx ->
            backend.latest.listener.onError(AntiPeepProtocol.FACE_ERROR_HW_UNAVAILABLE, "still dead")
            scheduler.drainNow()
            assertTrue(cb.errors.isEmpty())
            scheduler.advanceBy(AntiPeepProtocol.computeHwUnavailableRetryDelayMs(idx + 1))
        }
        assertEquals(8, backend.attempts.size)
        backend.latest.listener.onError(AntiPeepProtocol.FACE_ERROR_HW_UNAVAILABLE, "permanently dead")
        scheduler.drainNow()
        assertEquals(listOf(AntiPeepProtocol.ERROR_HW_UNAVAILABLE), cb.errors)
        assertTrue(cb.unlinked)
    }

    @Test
    fun teeSecureCameraEnforcesRecheckFloorWhileNonTeeKeepsLowInterval() {
        val scheduler = FakeScheduler()
        val backend = FakeFaceBackend().apply { isTeeSecureCamera = true }
        val fastConfig = ConfigSnapshot(
            recheckIntervalMs = 200,
            multiFaceEnabled = false,
        )
        val teeEngine = AntiPeepEngine(backend, scheduler, { fastConfig }, silentLogger)
        val cbTee = RecordingCallback()

        teeEngine.startSession(Any(), cbTee, 0, TargetScope.SYSTEM_UI.packageName)
        scheduler.drainNow()
        backend.latest.listener.onSucceeded()
        scheduler.drainNow()

        // On TEE, 200ms slider is floored to TEE_SUCCESS_RECHECK_FLOOR_MS (400ms)
        scheduler.advanceBy(AntiPeepProtocol.TEE_SUCCESS_RECHECK_FLOOR_MS - 1L)
        assertEquals(1, backend.attempts.size)
        scheduler.advanceBy(1L)
        assertEquals(2, backend.attempts.size)

        // On non-TEE (e.g. Xiaomi 12S), 200ms interval is preserved untouched
        val nonTeeScheduler = FakeScheduler()
        val nonTeeBackend = FakeFaceBackend().apply { isTeeSecureCamera = false }
        val nonTeeEngine = AntiPeepEngine(nonTeeBackend, nonTeeScheduler, { fastConfig }, silentLogger)
        nonTeeEngine.startSession(Any(), RecordingCallback(), 0, TargetScope.SYSTEM_UI.packageName)
        nonTeeScheduler.drainNow()
        nonTeeBackend.latest.listener.onSucceeded()
        nonTeeScheduler.drainNow()
        nonTeeScheduler.advanceBy(200L)
        assertEquals(2, nonTeeBackend.attempts.size)
    }
}
