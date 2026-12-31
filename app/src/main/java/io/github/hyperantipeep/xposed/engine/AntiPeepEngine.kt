package io.github.hyperantipeep.xposed.engine

import android.os.Handler
import android.os.SystemClock
import io.github.hyperantipeep.config.ConfigSnapshot
import io.github.hyperantipeep.config.MultiFaceStrategy
import io.github.hyperantipeep.xposed.ModuleLog

interface ScheduledTask {
    fun cancel()
}

interface EngineScheduler {
    fun nowMs(): Long
    fun post(action: () -> Unit)
    fun postDelayed(delayMs: Long, action: () -> Unit): ScheduledTask
}

class HandlerEngineScheduler(private val handler: Handler) : EngineScheduler {
    override fun nowMs(): Long = SystemClock.elapsedRealtime()

    override fun post(action: () -> Unit) {
        handler.post(action)
    }

    override fun postDelayed(delayMs: Long, action: () -> Unit): ScheduledTask {
        val runnable = Runnable { action() }
        handler.postDelayed(runnable, delayMs.coerceAtLeast(0L))
        return object : ScheduledTask {
            override fun cancel() {
                handler.removeCallbacks(runnable)
            }
        }
    }
}

interface EngineLogger {
    fun d(msg: String)
    fun i(msg: String)
    fun w(msg: String)
}

object ModuleEngineLogger : EngineLogger {
    override fun d(msg: String) = ModuleLog.d(msg)
    override fun i(msg: String) = ModuleLog.i(msg)
    override fun w(msg: String) = ModuleLog.w(msg)
}

/**
 * Unified 2D-face + time-sliced Camera2/YuNet multi-face anti-peep engine running inside
 * {@code system_server}.
 *
 * Key invariants:
 * - Single-threaded state transitions serialized on [scheduler].
 * - Single active front-camera user at any instant (either [FaceAuthBackend] OR [MultiFaceProbe]).
 * - Verdict polarity:
 *   - owner alone: (faceCount = 1, VERDICT_OWNER_ALONE)
 *   - owner absent / unmatched: (faceCount = 0, VERDICT_NOT_OWNER)
 *   - multi-face peeping: (faceCount >= 2, VERDICT_MULTI_FACE)
 * - Hide grace window ([ConfigSnapshot.hideGraceMs]) suppresses momentary blink flicker for absence,
 *   while multi-face peeping hides immediately with zero grace delay.
 * - Immediate stop on screen off, dead binder, fatal hardware error, or face lockout.
 */
class AntiPeepEngine(
    private val backend: FaceAuthBackend,
    private val scheduler: EngineScheduler,
    private val configProvider: () -> ConfigSnapshot,
    private val logger: EngineLogger = ModuleEngineLogger,
    private val multiFaceProbe: MultiFaceProbe? = null,
    private val ambientLightProvider: AmbientLightProvider? = null,
    private val lowLightObserver: ((LowLightSignal) -> Unit)? = null,
) {
    private enum class ReportedState {
        UNKNOWN,
        VERIFIED,
        HIDDEN,
    }

    private class ClientSession(
        val token: Any,
        val callback: AntiPeepClientCallback,
        val requestedUserId: Int,
        val effectiveUserId: Int,
        val opPackageName: String,
        var hasSucceeded: Boolean = false,
        var lastSuccessAtMs: Long = 0L,
        var reportedState: ReportedState = ReportedState.UNKNOWN,
        var hiddenByMultiFace: Boolean = false,
        var observedYuNetFace: Boolean = false,
        var unlinkDeath: (() -> Unit)? = null,
    )

    private class ActiveAttempt(
        val id: Long,
        val userId: Int,
        val startedAtMs: Long,
        val isPresenceRecheck: Boolean,
        var extendedWatchdogForLowLight: Boolean = false,
        var cancelHandle: CancelHandle? = null,
        var isSelfCanceled: Boolean = false,
        var observedMultiFaceHint: Boolean = false,
    )

    private val sessions = LinkedHashMap<Any, ClientSession>()
    private var activeAttempt: ActiveAttempt? = null
    private var nextAttemptId: Long = 0L
    private var pollTask: ScheduledTask? = null
    private var timeoutTask: ScheduledTask? = null
    private var consecutiveFailures: Int = 0
    private var consecutivePreemptions: Int = 0
    private var consecutiveHwUnavailable: Int = 0
    private var lastAttemptCanceledAtMs: Long = 0L
    private var lastGlobalSuccessUserId: Int = -1
    private var lastGlobalSuccessAtMs: Long = 0L
    private var lastAttemptUserId: Int = -1
    private var ambientSensorActive: Boolean = false
    private var lastLowLightHintAtMs: Long = 0L
    private var lastObservedCameraMeanY: Float = -1f
    private var lastObservedCameraMeanYAtMs: Long = 0L

    // Time-sliced multi-face probe state
    private var multiFaceGapTask: ScheduledTask? = null
    private var activeMultiFaceHandle: CancelHandle? = null
    private var activeMultiFaceProbeId: Long = -1L
    private var activeMultiFaceUserId: Int = -1
    private var activeMultiFaceBusyRetries: Int = 0
    private var multiFaceCooldownUntilMs: Long = 0L
    private var lastMultiFaceDetectedAtMs: Long = 0L

    init {
        ambientLightProvider?.setOnLuxChangedListener { lux ->
            scheduler.post { onAmbientLuxUpdated(lux) }
        }
    }

    fun hasEnrolledFaces(userId: Int): Boolean {
        return backend.hasEnrolledFaces(userId)
    }

    fun queryDiagnosticFaceStatus(userId: Int): Int {
        return backend.queryDiagnosticFaceStatus(userId)
    }

    fun startSession(
        token: Any,
        callback: AntiPeepClientCallback,
        userId: Int,
        opPackageName: String?,
    ) {
        val pkg = opPackageName?.takeIf { it.isNotBlank() } ?: "unknown"
        scheduler.post {
            startSessionInternal(token, callback, userId, pkg)
        }
    }

    fun cancelSession(token: Any, opPackageName: String? = null) {
        scheduler.post {
            cancelSessionInternal(token, opPackageName ?: "cancel")
        }
    }

    fun onConfigChanged(config: ConfigSnapshot) {
        scheduler.post {
            reconcileSessionsWithConfig(config)
            if (!config.multiFaceEnabled && isMultiFaceInFlight()) {
                val userId = activeMultiFaceUserId
                cancelMultiFaceStage()
                if (userId >= 0 && sessions.isNotEmpty()) {
                    completeOwnerVerified(userId, faceCount = 1)
                }
            }
        }
    }

    private fun isMultiFaceInFlight(): Boolean {
        return multiFaceGapTask != null || activeMultiFaceHandle != null
    }

    private fun isCycleInFlight(): Boolean {
        return activeAttempt != null || isMultiFaceInFlight()
    }

    private fun startSessionInternal(
        token: Any,
        callback: AntiPeepClientCallback,
        userId: Int,
        opPackageName: String,
    ) {
        val cfg = configProvider()
        if (!AntiPeepProtocol.isCallerAllowed(cfg, opPackageName)) {
            removeSession(token)
            logger.d("Session bypassed (disabled for $opPackageName); allowing content")
            callback.onVerdict(1, AntiPeepProtocol.VERDICT_OWNER_ALONE, 0)
            stopIfIdle()
            return
        }

        if (!backend.isInteractive()) {
            removeSession(token)
            logger.d("Session skipped (screen off) for $opPackageName")
            callback.onError(AntiPeepProtocol.ERROR_CANCELED)
            stopIfIdle()
            return
        }

        if (!backend.hasEnrolledFaces(userId)) {
            removeSession(token)
            logger.w("Session rejected: no enrolled 2D face for userId=$userId ($opPackageName)")
            callback.onError(AntiPeepProtocol.ERROR_FACE_NOT_ENROLLED)
            stopIfIdle()
            return
        }

        val effectiveUserId = backend.resolveEffectiveUserId(userId)
        removeSession(token)

        val unlink = callback.attachDeathRecipient {
            cancelSession(token, "binderDied:$opPackageName")
        }
        if (unlink == null) {
            logger.d("Session skipped (binder already dead) for $opPackageName")
            stopIfIdle()
            return
        }

        val session = ClientSession(
            token = token,
            callback = callback,
            requestedUserId = userId,
            effectiveUserId = effectiveUserId,
            opPackageName = opPackageName,
            unlinkDeath = unlink,
        )
        sessions[token] = session
        setAmbientSensorActive(true)

        val now = scheduler.nowMs()
        if (!cfg.multiFaceEnabled &&
            lastGlobalSuccessUserId == effectiveUserId &&
            lastGlobalSuccessAtMs > 0L &&
            now - lastGlobalSuccessAtMs < cfg.recheckIntervalMs / 2L
        ) {
            if (deliverVerdict(session, faceCount = 1, verdict = AntiPeepProtocol.VERDICT_OWNER_ALONE)) {
                session.hasSucceeded = true
                session.lastSuccessAtMs = lastGlobalSuccessAtMs
                session.reportedState = ReportedState.VERIFIED
            } else {
                removeSession(token)
                stopIfIdle()
                return
            }
        }

        logger.d(
            "Session started: pkg=$opPackageName userId=$userId(eff=$effectiveUserId) " +
                "activeSessions=${sessions.size}"
        )

        if (!isCycleInFlight()) {
            cancelPollTimer()
            consecutivePreemptions = 0
            consecutiveHwUnavailable = 0
            launchAttemptOrDeferForTeardown()
        } else {
            val current = activeAttempt
            if (current != null && current.userId != effectiveUserId && sessions.size == 1) {
                cancelActiveAttempt()
                cancelPollTimer()
                consecutivePreemptions = 0
                consecutiveHwUnavailable = 0
                launchAttemptOrDeferForTeardown()
            }
        }
    }

    private fun cancelSessionInternal(token: Any, reason: String) {
        val removed = removeSession(token) ?: return
        logger.d(
            "Session canceled: pkg=${removed.opPackageName} reason=$reason remaining=${sessions.size}"
        )
        if (sessions.isEmpty()) {
            stopIfIdle()
            return
        }
        val current = activeAttempt
        if (current != null &&
            current.userId == removed.effectiveUserId &&
            sessions.values.none { it.effectiveUserId == current.userId }
        ) {
            cancelActiveAttempt()
            cancelPollTimer()
            launchAttemptOrDeferForTeardown()
        } else if (isMultiFaceInFlight() &&
            activeMultiFaceUserId == removed.effectiveUserId &&
            sessions.values.none { it.effectiveUserId == activeMultiFaceUserId }
        ) {
            cancelMultiFaceStage()
            cancelPollTimer()
            launchAttemptOrDeferForTeardown()
        }
    }

    private fun reconcileSessionsWithConfig(cfg: ConfigSnapshot) {
        if (sessions.isEmpty()) return
        val toDisable = sessions.values.filter { !AntiPeepProtocol.isCallerAllowed(cfg, it.opPackageName) }
        for (session in toDisable) {
            removeSession(session.token)
            logger.d("Session disabled live for ${session.opPackageName}; allowing content")
            session.callback.onVerdict(1, AntiPeepProtocol.VERDICT_OWNER_ALONE, 0)
        }
        stopIfIdle()
    }

    private fun startNextAttempt() {
        cancelPollTimer()
        cancelMultiFaceStage()
        if (sessions.isEmpty()) {
            stopIfIdle()
            return
        }

        val cfg = configProvider()
        reconcileSessionsWithConfig(cfg)
        if (sessions.isEmpty()) return

        if (!backend.isInteractive()) {
            logger.d("Screen off detected before auth attempt; stopping ${sessions.size} session(s)")
            abortAllSessionsWithError(AntiPeepProtocol.ERROR_CANCELED)
            return
        }

        val distinctUsers = sessions.values.map { it.effectiveUserId }.distinct()
        val targetUserId = if (distinctUsers.size <= 1) {
            distinctUsers.first()
        } else {
            val prevIdx = distinctUsers.indexOf(lastAttemptUserId)
            distinctUsers[(prevIdx + 1) % distinctUsers.size]
        }
        lastAttemptUserId = targetUserId
        val attemptId = ++nextAttemptId
        val now = scheduler.nowMs()
        val userSessions = sessions.values.filter { it.effectiveUserId == targetUserId }
        val isPresenceRecheck = userSessions.isNotEmpty() &&
            userSessions.all { it.reportedState == ReportedState.VERIFIED }
        val isLowLight = isCurrentLowLight(now)
        val attempt = ActiveAttempt(
            id = attemptId,
            userId = targetUserId,
            startedAtMs = now,
            isPresenceRecheck = isPresenceRecheck,
            extendedWatchdogForLowLight = isLowLight,
        )
        activeAttempt = attempt

        val watchdogMs = LowLightPolicy.resolveWatchdogTimeoutMs(
            config = cfg,
            isPresenceRecheck = isPresenceRecheck,
            isLowLight = isLowLight,
        )
        if (isLowLight) {
            logger.d(
                "Low-light face attempt: recheck=$isPresenceRecheck watchdog=${watchdogMs}ms " +
                    "lux=${ambientLightProvider?.currentLux()} meanY=${recentCameraMeanY(now)}"
            )
        }

        cancelTimeoutTimer()
        timeoutTask = scheduler.postDelayed(watchdogMs) {
            onAttemptTimedOut(attemptId)
        }

        publishLowLightSignal(active = true, now = now)

        val listener = object : FaceAuthListener {
            override fun onSucceeded() {
                scheduler.post { onAttemptSucceeded(attemptId) }
            }

            override fun onFailed() {
                scheduler.post { onAttemptFailed(attemptId) }
            }

            override fun onError(errorCode: Int, errString: CharSequence?) {
                scheduler.post { onAttemptError(attemptId, errorCode, errString) }
            }

            override fun onMultiFaceHint() {
                scheduler.post { onAttemptMultiFaceHint(attemptId) }
            }

            override fun onLowLightHint(code: Int) {
                scheduler.post { onAttemptLowLightHint(attemptId, code) }
            }
        }

        attempt.cancelHandle = backend.authenticate(targetUserId, listener)
    }

    private fun onAttemptLowLightHint(attemptId: Long, code: Int) {
        val attempt = activeAttempt ?: return
        if (attempt.id != attemptId) return
        val now = scheduler.nowMs()
        lastLowLightHintAtMs = now
        extendActiveAttemptWatchdogForLowLight(attempt, now, source = "Face HAL (code=$code)")
        publishLowLightSignal(active = true, now = now)
    }

    private fun onAmbientLuxUpdated(lux: Float) {
        if (sessions.isEmpty()) return
        val now = scheduler.nowMs()
        val attempt = activeAttempt
        if (attempt != null && lux >= 0f && lux < LowLightPolicy.LOW_LIGHT_LUX_THRESHOLD) {
            extendActiveAttemptWatchdogForLowLight(attempt, now, source = "ambient sensor (lux=$lux)")
        }
        publishLowLightSignal(active = true, now = now)
    }

    private fun extendActiveAttemptWatchdogForLowLight(
        attempt: ActiveAttempt,
        now: Long,
        source: String,
    ) {
        if (attempt.extendedWatchdogForLowLight) return
        attempt.extendedWatchdogForLowLight = true
        val cfg = configProvider()
        val extendedMs = LowLightPolicy.resolveWatchdogTimeoutMs(
            config = cfg,
            isPresenceRecheck = attempt.isPresenceRecheck,
            isLowLight = true,
        )
        val elapsed = (now - attempt.startedAtMs).coerceAtLeast(0L)
        val remaining = (extendedMs - elapsed).coerceAtLeast(200L)
        cancelTimeoutTimer()
        val attemptId = attempt.id
        timeoutTask = scheduler.postDelayed(remaining) {
            onAttemptTimedOut(attemptId)
        }
        logger.d(
            "Low light detected by $source; extended watchdog to ${extendedMs}ms " +
                "(remaining=${remaining}ms)"
        )
    }

    private fun onAttemptMultiFaceHint(attemptId: Long) {
        val attempt = activeAttempt ?: return
        if (attempt.id != attemptId) return
        attempt.observedMultiFaceHint = true
        val cfg = configProvider()
        if (!cfg.multiFaceEnabled) return

        // HyperOS MiuiFaceService explicitly reported MG_UNLOCK_FACE_MULTI (27): hide immediately.
        logger.d("HyperOS face service reported multi-face hint; hiding immediately")
        lastMultiFaceDetectedAtMs = scheduler.nowMs()
        deliverMultiFaceHidden(attempt.userId, faceCount = 2)
    }

    private fun onAttemptSucceeded(attemptId: Long) {
        val attempt = activeAttempt ?: return
        if (attempt.id != attemptId) return
        activeAttempt = null
        cancelTimeoutTimer()
        consecutiveHwUnavailable = 0

        if (sessions.isEmpty()) {
            stopIfIdle()
            return
        }
        if (!backend.isInteractive()) {
            abortAllSessionsWithError(AntiPeepProtocol.ERROR_CANCELED)
            return
        }

        val now = scheduler.nowMs()
        val cfg = configProvider()
        val probe = multiFaceProbe
        val shouldProbeMultiFace = cfg.multiFaceEnabled &&
            probe != null &&
            probe.isSupported() &&
            now >= multiFaceCooldownUntilMs

        if (!shouldProbeMultiFace) {
            completeOwnerVerified(attempt.userId, faceCount = 1)
            return
        }

        if (cfg.multiFaceStrategy == MultiFaceStrategy.FAST_OPTIMISTIC && !attempt.observedMultiFaceHint) {
            val peeperRecentlyActive = (lastMultiFaceDetectedAtMs > 0L &&
                now - lastMultiFaceDetectedAtMs < AntiPeepProtocol.MULTI_FACE_RECENT_PEEPER_WINDOW_MS) ||
                sessions.values.any { it.effectiveUserId == attempt.userId && it.hiddenByMultiFace }
            if (!peeperRecentlyActive) {
                deliverOptimisticVerified(attempt.userId, now)
                if (sessions.isEmpty()) {
                    stopIfIdle()
                    return
                }
            }
        }

        val probeId = ++nextAttemptId
        activeMultiFaceProbeId = probeId
        activeMultiFaceUserId = attempt.userId
        activeMultiFaceBusyRetries = 0
        // Immediately notify fill-light controller that Stage 1 (owner 2D face) succeeded so
        // brightness freezes at the exact matched level during Stage 2 YuNet multi-face check.
        publishLowLightSignal(active = true, now = now)
        val releaseGapMs = if (backend.isTeeSecureCamera) {
            AntiPeepProtocol.MULTI_FACE_TEE_RELEASE_GAP_MS
        } else {
            AntiPeepProtocol.MULTI_FACE_RELEASE_GAP_MS
        }
        scheduleMultiFaceProbeLaunch(
            probeId = probeId,
            userId = attempt.userId,
            probe = probe,
            delayMs = releaseGapMs,
        )
    }

    private fun scheduleMultiFaceProbeLaunch(
        probeId: Long,
        userId: Int,
        probe: MultiFaceProbe,
        delayMs: Long,
    ) {
        multiFaceGapTask?.cancel()
        multiFaceGapTask = scheduler.postDelayed(delayMs) {
            multiFaceGapTask = null
            if (activeMultiFaceProbeId != probeId) return@postDelayed
            if (sessions.isEmpty()) {
                stopIfIdle()
                return@postDelayed
            }
            if (!backend.isInteractive()) {
                abortAllSessionsWithError(AntiPeepProtocol.ERROR_CANCELED)
                return@postDelayed
            }
            if (!configProvider().multiFaceEnabled) {
                activeMultiFaceProbeId = -1L
                activeMultiFaceUserId = -1
                activeMultiFaceBusyRetries = 0
                completeOwnerVerified(userId, faceCount = 1)
                return@postDelayed
            }

            val lowLightNow = isCurrentLowLight(scheduler.nowMs())
            activeMultiFaceHandle = probe.probe(isLowLightHint = lowLightNow) { result ->
                scheduler.post { onMultiFaceProbeResult(probeId, userId, result) }
            }
        }
    }

    private fun deliverOptimisticVerified(userId: Int, now: Long) {
        consecutiveFailures = 0
        consecutivePreemptions = 0
        consecutiveHwUnavailable = 0
        lastGlobalSuccessUserId = userId
        lastGlobalSuccessAtMs = now

        val deadTokens = mutableListOf<Any>()
        for (session in sessions.values) {
            if (session.effectiveUserId != userId) continue
            session.hasSucceeded = true
            session.lastSuccessAtMs = now
            session.hiddenByMultiFace = false
            if (session.reportedState != ReportedState.VERIFIED) {
                if (deliverVerdict(session, faceCount = 1, verdict = AntiPeepProtocol.VERDICT_OWNER_ALONE)) {
                    session.reportedState = ReportedState.VERIFIED
                } else {
                    deadTokens += session.token
                }
            }
        }
        deadTokens.forEach { removeSession(it) }
        publishLowLightSignal(active = sessions.isNotEmpty(), now = now)
    }

    private fun deliverMultiFaceHidden(userId: Int, faceCount: Int) {
        consecutiveFailures = 0
        consecutivePreemptions = 0
        consecutiveHwUnavailable = 0
        lastGlobalSuccessAtMs = 0L

        val deadTokens = mutableListOf<Any>()
        for (session in sessions.values) {
            if (session.effectiveUserId != userId) continue
            session.hiddenByMultiFace = true
            if (session.reportedState != ReportedState.HIDDEN) {
                if (deliverVerdict(session, faceCount = faceCount, verdict = AntiPeepProtocol.VERDICT_MULTI_FACE)) {
                    session.reportedState = ReportedState.HIDDEN
                    session.observedYuNetFace = false
                } else {
                    deadTokens += session.token
                }
            }
        }
        deadTokens.forEach { removeSession(it) }
        publishLowLightSignal(active = sessions.isNotEmpty(), now = scheduler.nowMs())
    }

    private fun onMultiFaceProbeResult(probeId: Long, userId: Int, result: MultiFaceResult) {
        if (activeMultiFaceProbeId != probeId) return
        activeMultiFaceHandle = null

        if (sessions.isEmpty()) {
            activeMultiFaceProbeId = -1L
            activeMultiFaceUserId = -1
            activeMultiFaceBusyRetries = 0
            stopIfIdle()
            return
        }
        if (!backend.isInteractive()) {
            activeMultiFaceProbeId = -1L
            activeMultiFaceUserId = -1
            activeMultiFaceBusyRetries = 0
            abortAllSessionsWithError(AntiPeepProtocol.ERROR_CANCELED)
            return
        }

        if (result is MultiFaceResult.Unavailable &&
            result.isRetryableBusy &&
            activeMultiFaceBusyRetries < AntiPeepProtocol.MULTI_FACE_MAX_BUSY_RETRIES
        ) {
            val cfg = configProvider()
            val probe = multiFaceProbe
            if (cfg.multiFaceEnabled && probe != null) {
                activeMultiFaceBusyRetries++
                logger.d(
                    "Multi-face probe camera busy (${result.reason}); retry " +
                        "$activeMultiFaceBusyRetries/${AntiPeepProtocol.MULTI_FACE_MAX_BUSY_RETRIES} after " +
                        "${AntiPeepProtocol.MULTI_FACE_CAMERA_BUSY_RETRY_DELAY_MS}ms"
                )
                scheduleMultiFaceProbeLaunch(
                    probeId = probeId,
                    userId = userId,
                    probe = probe,
                    delayMs = AntiPeepProtocol.MULTI_FACE_CAMERA_BUSY_RETRY_DELAY_MS,
                )
                return
            }
        }

        activeMultiFaceProbeId = -1L
        activeMultiFaceUserId = -1
        activeMultiFaceBusyRetries = 0

        when (result) {
            is MultiFaceResult.MultiFaceDetected -> {
                logger.d("Multi-face peeping detected (faces=${result.faceCount}); hiding immediately")
                lastMultiFaceDetectedAtMs = scheduler.nowMs()
                deliverMultiFaceHidden(userId, result.faceCount)
                if (sessions.isEmpty()) {
                    stopIfIdle()
                    return
                }
                scheduleNextPoll(configProvider().recheckIntervalMs.toLong())
            }
            is MultiFaceResult.SingleOrNoFace -> {
                val now = scheduler.nowMs()
                if (result.meanY >= 0f) {
                    lastObservedCameraMeanY = result.meanY
                    lastObservedCameraMeanYAtMs = now
                }
                val userSessions = sessions.values.filter { it.effectiveUserId == userId }
                if (result.faceCount >= 1) {
                    for (session in userSessions) {
                        session.observedYuNetFace = true
                    }
                }
                val allAlreadyVerified = userSessions.isNotEmpty() &&
                    userSessions.all { it.reportedState == ReportedState.VERIFIED }
                if (result.faceCount == 0 && allAlreadyVerified) {
                    val anyObservedYuNetFace = userSessions.any { it.observedYuNetFace }
                    val suppressDarkRehide = LowLightPolicy.shouldSuppressDarkNoFaceRehide(
                        frameMeanY = result.meanY,
                        ambientLux = ambientLightProvider?.currentLux(),
                        recentLowLightHint = hasRecentLowLightHint(now),
                        sessionObservedYuNetFace = anyObservedYuNetFace,
                    )
                    if (suppressDarkRehide) {
                        logger.d(
                            "Suppressing dark-frame YuNet no-face re-hide " +
                                "(meanY=${result.meanY}, lux=${ambientLightProvider?.currentLux()})"
                        )
                        completeOwnerVerified(userId = userId, faceCount = 1)
                    } else {
                        // All YuNet + ISP passes confirmed nobody is in front of the camera during a
                        // presence recheck; treat as absence immediately instead of refreshing lastSuccessAtMs.
                        processNonFatalFailure(userId, reason = "multi_face_no_face")
                    }
                } else {
                    val nextPollOverride = if (result.faceCount == 0) {
                        minOf(
                            configProvider().recheckIntervalMs.toLong(),
                            AntiPeepProtocol.RECHECK_NO_FACE_FAST_POLL_MS,
                        )
                    } else {
                        null
                    }
                    completeOwnerVerified(
                        userId = userId,
                        faceCount = 1,
                        nextPollDelayOverrideMs = nextPollOverride,
                    )
                }
            }
            is MultiFaceResult.Unavailable -> {
                val now = scheduler.nowMs()
                val cooldown = if (result.isPermissionError) {
                    AntiPeepProtocol.MULTI_FACE_PERMISSION_COOLDOWN_MS
                } else {
                    AntiPeepProtocol.MULTI_FACE_BUSY_COOLDOWN_MS
                }
                multiFaceCooldownUntilMs = now + cooldown
                logger.w(
                    "Multi-face probe unavailable (${result.reason}); falling back to 2D owner verdict " +
                        "for ${cooldown}ms"
                )
                completeOwnerVerified(userId, faceCount = 1)
            }
        }
    }

    private fun completeOwnerVerified(
        userId: Int,
        faceCount: Int,
        nextPollDelayOverrideMs: Long? = null,
    ) {
        val now = scheduler.nowMs()
        val cfg = configProvider()
        lastMultiFaceDetectedAtMs = 0L
        consecutiveFailures = 0
        consecutivePreemptions = 0
        consecutiveHwUnavailable = 0
        lastGlobalSuccessUserId = userId
        lastGlobalSuccessAtMs = now

        val deadTokens = mutableListOf<Any>()
        for (session in sessions.values) {
            if (session.effectiveUserId != userId) continue
            session.hasSucceeded = true
            session.lastSuccessAtMs = now
            session.hiddenByMultiFace = false
            if (session.reportedState != ReportedState.VERIFIED) {
                if (deliverVerdict(session, faceCount = faceCount, verdict = AntiPeepProtocol.VERDICT_OWNER_ALONE)) {
                    session.reportedState = ReportedState.VERIFIED
                } else {
                    deadTokens += session.token
                }
            }
        }
        deadTokens.forEach { removeSession(it) }

        if (sessions.isEmpty()) {
            stopIfIdle()
            return
        }
        publishLowLightSignal(active = true, now = now)
        if (!backend.isInteractive()) {
            abortAllSessionsWithError(AntiPeepProtocol.ERROR_CANCELED)
            return
        }

        val baseDelayMs = nextPollDelayOverrideMs ?: cfg.recheckIntervalMs.toLong()
        val effectiveDelayMs = if (backend.isTeeSecureCamera) {
            maxOf(baseDelayMs, AntiPeepProtocol.TEE_SUCCESS_RECHECK_FLOOR_MS)
        } else {
            baseDelayMs
        }
        scheduleNextPoll(effectiveDelayMs)
    }

    private fun onAttemptFailed(attemptId: Long) {
        val attempt = activeAttempt ?: return
        if (attempt.id != attemptId) return
        activeAttempt = null
        cancelTimeoutTimer()
        consecutiveHwUnavailable = 0
        processNonFatalFailure(attempt.userId, reason = "face_not_matched")
    }

    private fun onAttemptTimedOut(attemptId: Long) {
        val attempt = activeAttempt ?: return
        if (attempt.id != attemptId) return
        attempt.isSelfCanceled = true
        attempt.cancelHandle?.cancel()
        lastAttemptCanceledAtMs = scheduler.nowMs()
        activeAttempt = null
        cancelTimeoutTimer()
        consecutiveHwUnavailable = 0
        processNonFatalFailure(attempt.userId, reason = "watchdog_timeout")
    }

    private fun onAttemptError(attemptId: Long, errorCode: Int, errString: CharSequence?) {
        val attempt = activeAttempt ?: return
        if (attempt.id != attemptId) return
        if (attempt.isSelfCanceled) {
            activeAttempt = null
            cancelTimeoutTimer()
            return
        }
        activeAttempt = null
        cancelTimeoutTimer()

        if (sessions.isEmpty()) {
            stopIfIdle()
            return
        }

        when {
            AntiPeepProtocol.isTimeoutError(errorCode) -> {
                consecutiveHwUnavailable = 0
                processNonFatalFailure(attempt.userId, reason = "hal_timeout")
            }
            AntiPeepProtocol.isTransientHwUnavailableError(errorCode) -> {
                consecutiveHwUnavailable++
                if (!backend.isInteractive()) {
                    abortAllSessionsWithError(AntiPeepProtocol.ERROR_CANCELED)
                } else if (consecutiveHwUnavailable <= AntiPeepProtocol.MAX_TRANSIENT_HW_UNAVAILABLE) {
                    val retryMs = maxOf(
                        AntiPeepProtocol.computeHwUnavailableRetryDelayMs(consecutiveHwUnavailable),
                        remainingSelfCancelCooldownMs(),
                    )
                    logger.w(
                        "Transient face error=$errorCode ($errString) " +
                            "count=$consecutiveHwUnavailable/${AntiPeepProtocol.MAX_TRANSIENT_HW_UNAVAILABLE}; " +
                            "retaining hide state and retrying in ${retryMs}ms"
                    )
                    scheduleNextPoll(retryMs)
                } else {
                    val engineErr = AntiPeepProtocol.mapFaceErrorToEngineError(errorCode)
                    logger.w(
                        "Persistent face error=$errorCode ($errString) after $consecutiveHwUnavailable attempts; " +
                            "stopping sessions for userId=${attempt.userId} with engineError=$engineErr"
                    )
                    abortUserSessionsWithError(attempt.userId, engineErr)
                    if (sessions.isNotEmpty()) {
                        launchAttemptOrDeferForTeardown()
                    } else {
                        stopIfIdle()
                    }
                }
            }
            AntiPeepProtocol.isFatalFaceError(errorCode) -> {
                val engineErr = AntiPeepProtocol.mapFaceErrorToEngineError(errorCode)
                logger.w(
                    "Fatal face error=$errorCode ($errString); stopping sessions for " +
                        "userId=${attempt.userId} with engineError=$engineErr"
                )
                abortUserSessionsWithError(attempt.userId, engineErr)
                if (sessions.isNotEmpty()) {
                    launchAttemptOrDeferForTeardown()
                } else {
                    stopIfIdle()
                }
            }
            AntiPeepProtocol.isPreemptOrCancelError(errorCode) -> {
                consecutivePreemptions++
                logger.d(
                    "Face auth externally canceled/busy (err=$errorCode, count=$consecutivePreemptions)"
                )
                if (consecutivePreemptions > AntiPeepProtocol.MAX_EXTERNAL_PREEMPTIONS) {
                    logger.w("Too many external face preemptions; yielding gracefully")
                    abortUserSessionsWithError(attempt.userId, AntiPeepProtocol.ERROR_PREEMPTED)
                    stopIfIdle()
                } else if (!backend.isInteractive()) {
                    abortAllSessionsWithError(AntiPeepProtocol.ERROR_CANCELED)
                } else {
                    val cfg = configProvider()
                    val cooldown = maxOf(
                        cfg.backoffMaxMs.toLong(),
                        AntiPeepProtocol.MIN_PREEMPT_COOLDOWN_MS,
                    )
                    scheduleNextPoll(cooldown)
                }
            }
            else -> {
                logger.d("Transient face error=$errorCode ($errString)")
                processNonFatalFailure(attempt.userId, reason = "face_error_$errorCode")
            }
        }
    }

    private fun processNonFatalFailure(userId: Int, reason: String) {
        if (sessions.isEmpty()) {
            stopIfIdle()
            return
        }

        val now = scheduler.nowMs()
        val cfg = configProvider()
        consecutiveFailures++
        var anyInGraceWindow = false
        val deadTokens = mutableListOf<Any>()

        val isFullTimeout = reason == "watchdog_timeout" || reason == "hal_timeout"
        for (session in sessions.values) {
            if (session.effectiveUserId != userId) continue
            val inGrace = !isFullTimeout &&
                session.hasSucceeded &&
                (now - session.lastSuccessAtMs < cfg.hideGraceMs)
            if (inGrace) {
                anyInGraceWindow = true
                continue
            }
            if (session.reportedState != ReportedState.HIDDEN) {
                if (deliverVerdict(session, faceCount = 0, verdict = AntiPeepProtocol.VERDICT_NOT_OWNER)) {
                    session.reportedState = ReportedState.HIDDEN
                    session.hiddenByMultiFace = false
                    session.observedYuNetFace = false
                } else {
                    deadTokens += session.token
                }
            }
        }
        deadTokens.forEach { removeSession(it) }

        if (sessions.isEmpty()) {
            stopIfIdle()
            return
        }
        publishLowLightSignal(active = true, now = now)
        if (!backend.isInteractive()) {
            abortAllSessionsWithError(AntiPeepProtocol.ERROR_CANCELED)
            return
        }

        val baseRetryDelayMs = AntiPeepProtocol.computeRetryDelayMs(
            consecutiveFailures = consecutiveFailures,
            inGraceWindow = anyInGraceWindow,
            config = cfg,
        )
        val retryDelayMs = if (reason == "watchdog_timeout") {
            maxOf(baseRetryDelayMs, AntiPeepProtocol.SELF_CANCEL_RETRY_FLOOR_MS)
        } else {
            maxOf(baseRetryDelayMs, remainingSelfCancelCooldownMs())
        }
        logger.d(
            "Non-fatal failure ($reason) count=$consecutiveFailures inGrace=$anyInGraceWindow " +
                "nextRetry=${retryDelayMs}ms"
        )
        scheduleNextPoll(retryDelayMs)
    }

    private fun deliverVerdict(session: ClientSession, faceCount: Int, verdict: Int): Boolean {
        val ok = session.callback.onVerdict(faceCount, verdict, 0)
        if (!ok) {
            logger.d("Removing dead anti-peep client: ${session.opPackageName}")
        }
        return ok
    }

    private fun abortUserSessionsWithError(userId: Int, engineError: Int) {
        val targets = sessions.values.filter { it.effectiveUserId == userId }
        for (session in targets) {
            removeSession(session.token)
            session.callback.onError(engineError)
        }
    }

    private fun abortAllSessionsWithError(engineError: Int) {
        val snapshot = sessions.values.toList()
        for (session in snapshot) {
            removeSession(session.token)
            session.callback.onError(engineError)
        }
        stopIfIdle()
    }

    private fun removeSession(token: Any): ClientSession? {
        val removed = sessions.remove(token) ?: return null
        removed.unlinkDeath?.invoke()
        removed.unlinkDeath = null
        return removed
    }

    private fun remainingSelfCancelCooldownMs(): Long {
        if (lastAttemptCanceledAtMs <= 0L) return 0L
        val elapsed = (scheduler.nowMs() - lastAttemptCanceledAtMs).coerceAtLeast(0L)
        return (AntiPeepProtocol.SELF_CANCEL_RETRY_FLOOR_MS - elapsed).coerceAtLeast(0L)
    }

    private fun launchAttemptOrDeferForTeardown() {
        val remaining = remainingSelfCancelCooldownMs()
        if (remaining > 0L) {
            logger.d("Deferring face auth ${remaining}ms for camera teardown cooldown")
            scheduleNextPoll(remaining)
        } else {
            startNextAttempt()
        }
    }

    private fun scheduleNextPoll(delayMs: Long) {
        cancelPollTimer()
        pollTask = scheduler.postDelayed(delayMs) {
            startNextAttempt()
        }
    }

    private fun cancelActiveAttempt() {
        val current = activeAttempt ?: return
        current.isSelfCanceled = true
        current.cancelHandle?.cancel()
        lastAttemptCanceledAtMs = scheduler.nowMs()
        activeAttempt = null
        cancelTimeoutTimer()
    }

    private fun cancelMultiFaceStage() {
        multiFaceGapTask?.cancel()
        multiFaceGapTask = null
        activeMultiFaceHandle?.cancel()
        activeMultiFaceHandle = null
        activeMultiFaceProbeId = -1L
        activeMultiFaceUserId = -1
        activeMultiFaceBusyRetries = 0
    }

    private fun cancelPollTimer() {
        pollTask?.cancel()
        pollTask = null
    }

    private fun cancelTimeoutTimer() {
        timeoutTask?.cancel()
        timeoutTask = null
    }

    private fun setAmbientSensorActive(active: Boolean) {
        if (ambientSensorActive == active) return
        ambientSensorActive = active
        ambientLightProvider?.onSessionActiveChanged(active)
    }

    private fun hasRecentLowLightHint(now: Long): Boolean {
        return lastLowLightHintAtMs > 0L && (now - lastLowLightHintAtMs) <= LowLightPolicy.LOW_LIGHT_HINT_MEMORY_MS
    }

    private fun recentCameraMeanY(now: Long): Float? {
        if (lastObservedCameraMeanY < 0f || lastObservedCameraMeanYAtMs <= 0L) return null
        return if ((now - lastObservedCameraMeanYAtMs) <= LowLightPolicy.CAMERA_MEAN_Y_MEMORY_MS) {
            lastObservedCameraMeanY
        } else {
            null
        }
    }

    private fun isCurrentLowLight(now: Long): Boolean {
        return LowLightPolicy.isLowLightCondition(
            ambientLux = ambientLightProvider?.currentLux(),
            recentLowLightHint = hasRecentLowLightHint(now),
            recentMeanY = recentCameraMeanY(now),
        )
    }

    private fun publishLowLightSignal(active: Boolean, now: Long) {
        val observer = lowLightObserver ?: return
        val anyUnverified = active && sessions.values.any { it.reportedState != ReportedState.VERIFIED }
        val awaitingMultiFace = anyUnverified && activeMultiFaceProbeId >= 0L
        val verifiedGuarding = active && sessions.isNotEmpty() && !anyUnverified
        observer.invoke(
            LowLightSignal(
                active = active,
                needsOwnerVerification = anyUnverified,
                ambientLux = ambientLightProvider?.currentLux(),
                halLowLightHint = hasRecentLowLightHint(now),
                cameraMeanY = recentCameraMeanY(now),
                ownerMatchedAwaitingMultiFace = awaitingMultiFace,
                verifiedGuardingActive = verifiedGuarding,
            )
        )
    }

    private fun stopIfIdle() {
        if (sessions.isNotEmpty()) return
        cancelActiveAttempt()
        cancelMultiFaceStage()
        cancelPollTimer()
        cancelTimeoutTimer()
        setAmbientSensorActive(false)
        publishLowLightSignal(active = false, now = scheduler.nowMs())
        consecutiveFailures = 0
        consecutivePreemptions = 0
        consecutiveHwUnavailable = 0
    }
}
