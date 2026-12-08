package io.github.hyperantipeep.xposed.hooks

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import io.github.hyperantipeep.xposed.HookRegistry
import io.github.hyperantipeep.xposed.ModuleLog
import java.lang.reflect.Method
import java.util.WeakHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-JVM damped harmonic spring physics curve used to drive 120Hz notification card
 * expansion, contraction, and content glide with HyperOS-style elastic softness.
 */
internal object SpringPhysics {
    const val REVEAL_DURATION_MS = 460L
    const val HIDE_DURATION_MS = 360L

    private const val REVEAL_DAMPING = 0.72f
    private const val REVEAL_OMEGA = 15.0f

    private const val HIDE_DAMPING = 0.80f
    private const val HIDE_OMEGA = 17.5f

    /**
     * Evaluates a normalized damped harmonic spring response in [0, 1] with smooth endpoints
     * (`evaluate(0f) == 0f`, `evaluate(1f) == 1f`) and gentle under-damped overshoot in between.
     */
    fun evaluate(fraction: Float, isReveal: Boolean): Float {
        val t = fraction.coerceIn(0f, 1f)
        if (t <= 0f) return 0f
        if (t >= 1f) return 1f
        val zeta = if (isReveal) REVEAL_DAMPING else HIDE_DAMPING
        val omega = if (isReveal) REVEAL_OMEGA else HIDE_OMEGA
        val raw = rawUnderDamped(t, zeta, omega)
        val end = rawUnderDamped(1f, zeta, omega)
        // Smoothly pull the tiny residual tail to exact 1.0 without introducing a kink
        val residual = (1f - end) * t * t * t
        return raw + residual
    }

    private fun rawUnderDamped(t: Float, zeta: Float, omega: Float): Float {
        val wd = omega * sqrt((1f - zeta * zeta).coerceAtLeast(0.0001f))
        val decay = exp(-zeta * omega * t)
        val c = cos(wd * t)
        val s = (zeta / sqrt((1f - zeta * zeta).coerceAtLeast(0.0001f))) * sin(wd * t)
        return 1f - decay * (c + s)
    }

    /**
     * Computes a gentle elastic tuck impulse (peaks near t~0.28, settles cleanly to 0 at t=1)
     * for hiding/collapsing transitions so even same-height rows feel softly cushioned.
     */
    fun hideTuckImpulse(fraction: Float, amplitude: Float): Float {
        val t = fraction.coerceIn(0f, 1f)
        if (t <= 0f || t >= 1f) return 0f
        return sin(PI * t).toFloat() * (1f - t) * amplitude
    }
}

/**
 * Coordinates 120Hz soft-spring reveal/collapse transitions on HyperOS `ExpandableNotificationRow`
 * instances for both floating heads-up banners and lockscreen notifications:
 * - Drives card height smoothly via `setActualHeight(h, notifyListeners)` with under-damped
 *   spring physics (gentle ~3.8% soft overshoot on reveal, cushioned snappy contraction on hide).
 * - Adds a subtle top-anchored elastic card breath (`scaleX`/`scaleY`, `pivotY = 0`) so even
 *   single-line notifications whose redacted and revealed heights match still feel silky and alive.
 * - Cross-glides `mPublicLayout` and `mPrivateLayout` (`translationY` + `alpha`) in lockstep with
 *   the spring height curve, eliminating the stiff snap of stock `setHideSensitive`.
 */
internal object NotificationRevealAnimator {
    private val OUTGOING_INTERPOLATOR = PathInterpolator(0.4f, 0f, 1f, 1f)
    private val ALPHA_IN_INTERPOLATOR = PathInterpolator(0.16f, 1f, 0.30f, 1f)

    private data class RunningTransition(
        val animator: ValueAnimator,
        val outgoing: View?,
        val incoming: View?,
    )

    private val runningTransitions = WeakHashMap<View, RunningTransition>()

    @Volatile
    private var getActualHeightMethod: Method? = null

    @Volatile
    private var getIntrinsicHeightMethod: Method? = null

    @Volatile
    private var setActualHeightMethod: Method? = null

    @Volatile
    private var setActualHeightAnimatingMethod: Method? = null

    @Volatile
    private var setSensitiveMethod: Method? = null

    @Volatile
    private var setHideSensitiveMethod: Method? = null

    @Volatile
    private var setHideSensitive2Method: Method? = null

    @Volatile
    private var setHideSensitiveForIntrinsicHeightMethod: Method? = null

    @Volatile
    private var notifyHeightChangedMethod: Method? = null

    @Volatile
    private var notifyHeightChanged2Method: Method? = null

    @Volatile
    private var getInjectorMethod: Method? = null

    @Volatile
    private var getInjectorProbedClass: Class<*>? = null

    @Volatile
    private var setStateFlowValueMethod: Method? = null

    @Volatile
    private var dependencyClass: Class<*>? = null

    @Volatile
    private var sensitiveControllerClass: Class<*>? = null

    @Volatile
    private var getDependencyInnerMethod: Method? = null

    @Volatile
    private var showSensitiveByAppLockMethod: Method? = null

    @Volatile
    private var cachedSensitiveController: Any? = null

    /**
     * Caches `NotificationSensitiveController` from `SensitiveContentCoordinatorInjectorImpl`
     * (HyperOS 4) when available, serving as a zero-overhead path for [isRealAppLockHidden]
     * alongside `Dependency.sDependency`.
     */
    fun captureSensitiveControllerFromCoordinator(coordinator: Any?) {
        if (coordinator == null || cachedSensitiveController != null) return
        val injector = NotificationCompatExtractor.extractCoordinatorInjector(coordinator) ?: return
        val ctrl = HookRegistry.getFieldValue(injector, "notificationSensitiveController")
            ?: HookRegistry.getFieldValueByPredicate(injector) { field ->
                !java.lang.reflect.Modifier.isStatic(field.modifiers) &&
                    field.type.name.contains("NotificationSensitiveController")
            }
        if (ctrl != null) {
            cachedSensitiveController = ctrl
        }
    }

    /**
     * Queries HyperOS's authoritative AppLock check (`NotificationSensitiveController.showSensitiveByAppLock`)
     * directly instead of reading `entry.hideSensitiveByAppLock`, because HyperOS's
     * `SensitiveContentCoordinatorImpl` overwrites `hideSensitiveByAppLock` with
     * `showSensitiveByAppLock(entry) || hideSensitiveByAON`.
     */
    fun isRealAppLockHidden(entry: Any?): Boolean {
        if (entry == null) return false
        val fromController = runCatching {
            val controller = cachedSensitiveController ?: run {
                val loader = entry.javaClass.classLoader
                val depCls = dependencyClass
                    ?: HookRegistry.findClass("com.android.systemui.Dependency", loader)?.also { dependencyClass = it }
                    ?: return@runCatching null
                val ctrlCls = sensitiveControllerClass
                    ?: HookRegistry.findClass(
                        "com.android.systemui.statusbar.notification.policy.NotificationSensitiveController",
                        loader,
                    )?.also { sensitiveControllerClass = it }
                    ?: return@runCatching null
                val sDep = HookRegistry.findField(depCls, "sDependency")?.get(null) ?: return@runCatching null
                val getDep = getDependencyInnerMethod
                    ?: HookRegistry.findMethod(depCls, "getDependencyInner", Any::class.java)
                        ?.also { getDependencyInnerMethod = it }
                    ?: return@runCatching null
                getDep.invoke(sDep, ctrlCls)?.also { cachedSensitiveController = it }
            } ?: return@runCatching null
            val showMethod = showSensitiveByAppLockMethod
                ?: HookRegistry.findMethodByArity(controller.javaClass, "showSensitiveByAppLock", 1)
                    ?.also { showSensitiveByAppLockMethod = it }
                ?: return@runCatching null
            showMethod.invoke(controller, entry) as? Boolean
        }.getOrNull()
        if (fromController != null) return fromController

        // Fallback if Dependency.sDependency / injector controller is unavailable:
        // read from entry (OS3) or entry.mSbn (OS4), treating hideSensitiveByAppLock as genuine
        // AppLock only when hideSensitiveByAON is NOT set.
        val appLockField = NotificationCompatExtractor.getSensitiveFlag(entry, "hideSensitiveByAppLock") ?: false
        val aonField = NotificationCompatExtractor.getSensitiveFlag(entry, "hideSensitiveByAON") ?: false
        return appLockField && !aonField
    }

    fun applySensitiveState(
        rowObj: Any?,
        shouldHide: Boolean,
        isHeadsUp: Boolean,
        animated: Boolean,
        sensitiveHiddenInGeneral: Boolean = false,
    ) {
        if (rowObj == null) return
        val row = rowObj as? View
        if (row == null) {
            ModuleLog.w(
                "[SystemUI] NotificationRevealAnimator ignored non-View row: ${rowObj.javaClass.name}"
            )
            return
        }
        resolveMethods(row.javaClass)

        val hadRunning = cancelRunning(row)

        val prevShowingPublic = (HookRegistry.getFieldValue(row, "mShowingPublic") as? Boolean) ?: false
        val wasInitialized = (HookRegistry.getFieldValue(row, "mShowingPublicInitialized") as? Boolean) ?: false
        val currentActual = runCatching { (getActualHeightMethod?.invoke(row) as? Int) ?: 0 }.getOrDefault(0)
        val startHeight = if (currentActual > 0) currentActual else row.height

        val publicLayout = HookRegistry.getFieldValue(row, "mPublicLayout") as? View
        val privateLayout = HookRegistry.getFieldValue(row, "mPrivateLayout") as? View
        val visuallyShowingPublic = prevShowingPublic ||
            (publicLayout?.visibility == View.VISIBLE && privateLayout?.visibility != View.VISIBLE)

        // Update sensitivity flags first so getIntrinsicHeight() reflects the destination height.
        runCatching {
            setHideSensitiveForIntrinsicHeightMethod?.invoke(row, shouldHide)
            setSensitiveMethod?.invoke(row, shouldHide, sensitiveHiddenInGeneral)
        }.onFailure { tr ->
            ModuleLog.w("[SystemUI] NotificationRevealAnimator sensitivity flag update failed", tr)
            return
        }

        val intrinsicTarget = runCatching { (getIntrinsicHeightMethod?.invoke(row) as? Int) ?: 0 }.getOrDefault(0)
        val targetHeight = if (intrinsicTarget > 0) intrinsicTarget else startHeight
        val hasHeightDelta = startHeight > 0 && targetHeight > 0 && abs(targetHeight - startHeight) >= 4

        val stateActuallyChanged = !wasInitialized || visuallyShowingPublic != shouldHide || hadRunning
        val canCustomAnimate = animated &&
            stateActuallyChanged &&
            row.isAttachedToWindow &&
            row.visibility == View.VISIBLE &&
            (publicLayout != null || privateLayout != null)

        // On pinned heads-up banners, ExpandableNotificationRow.setHideSensitive() calls
        // notifyHeightChanged(true) whenever getActualHeight() != getIntrinsicHeight(), which wakes
        // NotificationStackScrollLayout to run a competing linear height animator and snap scaleX/Y
        // back to 1.0 in ViewState.applyToView(). Pre-aligning mActualHeight across the silent
        // setHideSensitive() call suppresses that competing NSSL pass so our 120Hz spring owns the
        // card smoothly from startHeight to targetHeight without interference.
        if (isHeadsUp && canCustomAnimate && hasHeightDelta) {
            runCatching { setActualHeightMethod?.invoke(row, targetHeight, false) }
        }

        // Apply logical sensitivity state silently (without stock linear fade) so HyperOS
        // updates mSensitive, mShowingPublic, background tint, and expand buttons cleanly.
        runCatching {
            val hide4 = setHideSensitiveMethod
            if (hide4 != null) {
                hide4.invoke(row, shouldHide, false, 0L, 0L)
            } else {
                setHideSensitive2Method?.invoke(row, shouldHide, false)
            }
        }.onFailure { tr ->
            ModuleLog.w("[SystemUI] NotificationRevealAnimator logical state update failed", tr)
            return
        }

        // HyperOS 4 Compose / ViewModel alignment: sync row.getInjector().viewModel._shouldShowPublic
        syncRowViewModelShouldShowPublic(row, shouldHide)

        if (isHeadsUp && canCustomAnimate && hasHeightDelta) {
            runCatching { setActualHeightMethod?.invoke(row, startHeight, false) }
        }

        ModuleLog.d(
            "[SystemUI] RevealAnim isHun=$isHeadsUp hide=$shouldHide anim=$animated " +
                "run=$canCustomAnimate vis=${row.visibility} att=${row.isAttachedToWindow} " +
                "pub=$prevShowingPublic/$visuallyShowingPublic h=$startHeight->$targetHeight"
        )

        if (!canCustomAnimate) {
            if (animated && stateActuallyChanged && row.isAttachedToWindow &&
                publicLayout == null && privateLayout == null
            ) {
                // Fallback for future Android / HyperOS row layouts where layout field names differ
                runCatching {
                    setHideSensitiveMethod?.invoke(row, shouldHide, true, 0L, 360L)
                }
            }
            resetRowTransforms(row)
            return
        }

        val isReveal = !shouldHide
        val isSummary = (HookRegistry.getFieldValue(row, "mIsSummaryWithChildren") as? Boolean) ?: false
        val childrenContainer = if (isSummary) {
            HookRegistry.getFieldValue(row, "mChildrenContainer") as? View
        } else {
            null
        }
        val privateView = childrenContainer ?: privateLayout
        val outgoingView = if (shouldHide) privateView else publicLayout
        val incomingView = if (shouldHide) publicLayout else privateView

        val density = row.resources?.displayMetrics?.density ?: 3f
        val durationMs = if (isReveal) SpringPhysics.REVEAL_DURATION_MS else SpringPhysics.HIDE_DURATION_MS
        val notifyListenersDuringAnim = !isHeadsUp
        val minAnimHeight = minOf(startHeight, targetHeight).coerceAtLeast(1)
        val maxAnimHeight = maxOf(startHeight, targetHeight).coerceAtLeast(minAnimHeight)

        if (hasHeightDelta) {
            runCatching {
                setActualHeightAnimatingMethod?.invoke(row, true)
                setActualHeightMethod?.invoke(row, startHeight, notifyListenersDuringAnim)
            }
        }

        // Anchor top-center AFTER setActualHeight (ActivatableNotificationView.setActualHeight
        // resets pivotY = height / 2f) so elastic expansion blooms downward with zero top wobble.
        row.pivotX = (row.width * 0.5f).coerceAtLeast(1f)
        row.pivotY = 0f

        // Layer 1: Outgoing content dissolves smoothly out of the way
        if (outgoingView != null && outgoingView !== incomingView) {
            outgoingView.animate().cancel()
            outgoingView.visibility = View.VISIBLE
            outgoingView.alpha = 1f
            outgoingView.translationY = 0f
            val outShift = if (isReveal) 7f * density else -5f * density
            val outDuration = if (isReveal) 165L else 105L
            outgoingView.animate()
                .alpha(0f)
                .translationY(outShift)
                .setDuration(outDuration)
                .setInterpolator(OUTGOING_INTERPOLATOR)
                .withEndAction {
                    outgoingView.visibility = View.INVISIBLE
                    outgoingView.alpha = 1f
                    outgoingView.translationY = 0f
                }
                .start()
        }

        // Layer 2: Incoming content initial pose (glided in lockstep with the spring animator)
        val incomingStartShiftY = if (isReveal) -11f * density else 6f * density
        if (incomingView != null) {
            incomingView.animate().cancel()
            incomingView.visibility = View.VISIBLE
            incomingView.alpha = 0f
            incomingView.translationY = incomingStartShiftY
        }

        val startScaleX = if (isHeadsUp) 0.970f else 0.986f
        val startScaleY = if (isHeadsUp) 0.948f else 0.976f
        val hideTuckAmp = if (isHeadsUp) 0.034f else 0.018f
        val alphaStartFrac = if (isReveal) 0.08f else 0.06f
        val alphaSpanFrac = if (isReveal) 0.62f else 0.56f

        // Layer 3: Unified 120Hz damped harmonic spring driving height + elastic breath + glide
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                if (!row.isAttachedToWindow) {
                    anim.cancel()
                    return@addUpdateListener
                }
                val t = (anim.animatedValue as? Float) ?: 1f
                val spring = SpringPhysics.evaluate(t, isReveal)

                if (hasHeightDelta) {
                    // Clamp layout clip height to [minAnimHeight, maxAnimHeight] so bottom rounded
                    // corners and the mini drag bar never clip against row.height while the GPU
                    // scaleX/scaleY carries the soft elastic spring overshoot cleanly.
                    val h = (startHeight + (targetHeight - startHeight) * spring)
                        .roundToInt()
                        .coerceIn(minAnimHeight, maxAnimHeight)
                    runCatching { setActualHeightMethod?.invoke(row, h, notifyListenersDuringAnim) }
                }

                // Re-anchor top-center after setActualHeight so ActivatableNotificationView's
                // pivotY = h / 2f does not pull the top edge of the card off-anchor.
                row.pivotX = (row.width * 0.5f).coerceAtLeast(1f)
                row.pivotY = 0f

                if (isReveal) {
                    row.scaleX = startScaleX + (1f - startScaleX) * spring
                    row.scaleY = startScaleY + (1f - startScaleY) * spring
                } else {
                    val tuck = SpringPhysics.hideTuckImpulse(t, hideTuckAmp)
                    row.scaleX = 1f - tuck * 0.55f
                    row.scaleY = 1f - tuck
                }

                if (incomingView != null) {
                    incomingView.translationY = incomingStartShiftY * (1f - spring)
                    val alphaT = ((t - alphaStartFrac) / alphaSpanFrac).coerceIn(0f, 1f)
                    incomingView.alpha = ALPHA_IN_INTERPOLATOR.getInterpolation(alphaT)
                }
            }
            addListener(
                object : AnimatorListenerAdapter() {
                    private var canceled = false

                    override fun onAnimationCancel(animation: Animator) {
                        canceled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        val current = runningTransitions[row]
                        if (current?.animator === animation) {
                            runningTransitions.remove(row)
                        }
                        row.scaleX = 1f
                        row.scaleY = 1f
                        val settledHeight = if (targetHeight > 0) targetHeight else row.height
                        if (settledHeight > 0) {
                            row.pivotY = settledHeight * 0.5f
                        }
                        if (incomingView != null) {
                            incomingView.alpha = 1f
                            incomingView.translationY = 0f
                        }
                        if (hasHeightDelta) {
                            runCatching {
                                setActualHeightAnimatingMethod?.invoke(row, false)
                                if (!canceled) {
                                    setActualHeightMethod?.invoke(row, targetHeight, false)
                                    invokeNotifyHeightChanged(row, needsAnimation = false)
                                }
                            }
                        }
                    }
                },
            )
        }

        runningTransitions[row] = RunningTransition(animator, outgoingView, incomingView)
        animator.start()
    }

    private fun cancelRunning(row: View): Boolean {
        val existing = runningTransitions.remove(row) ?: return false
        existing.animator.cancel()
        existing.outgoing?.let {
            it.animate().cancel()
            it.alpha = 1f
            it.translationY = 0f
        }
        existing.incoming?.let {
            it.animate().cancel()
            it.alpha = 1f
            it.translationY = 0f
        }
        return true
    }

    private fun resetRowTransforms(row: View) {
        row.scaleX = 1f
        row.scaleY = 1f
        (HookRegistry.getFieldValue(row, "mPublicLayout") as? View)?.let {
            it.animate().cancel()
            it.translationY = 0f
        }
        (HookRegistry.getFieldValue(row, "mPrivateLayout") as? View)?.let {
            it.animate().cancel()
            it.translationY = 0f
        }
    }

    private fun resolveMethods(rowClass: Class<*>) {
        if (setHideSensitiveMethod != null && setActualHeightMethod != null) return
        val boolType = Boolean::class.javaPrimitiveType!!
        val intType = Int::class.javaPrimitiveType!!
        val longType = Long::class.javaPrimitiveType!!

        if (getActualHeightMethod == null) {
            getActualHeightMethod = HookRegistry.findMethod(rowClass, "getActualHeight")
        }
        if (getIntrinsicHeightMethod == null) {
            getIntrinsicHeightMethod = HookRegistry.findMethod(rowClass, "getIntrinsicHeight")
        }
        if (setActualHeightMethod == null) {
            setActualHeightMethod = HookRegistry.findMethod(rowClass, "setActualHeight", intType, boolType)
        }
        if (setActualHeightAnimatingMethod == null) {
            setActualHeightAnimatingMethod = HookRegistry.findMethod(rowClass, "setActualHeightAnimating", boolType)
        }
        if (setSensitiveMethod == null) {
            setSensitiveMethod = HookRegistry.findMethod(rowClass, "setSensitive", boolType, boolType)
        }
        if (setHideSensitiveMethod == null) {
            setHideSensitiveMethod = HookRegistry.findMethod(
                rowClass,
                "setHideSensitive",
                boolType,
                boolType,
                longType,
                longType,
            )
        }
        if (setHideSensitive2Method == null) {
            setHideSensitive2Method = HookRegistry.findMethod(
                rowClass,
                "setHideSensitive",
                boolType,
                boolType,
            )
        }
        if (setHideSensitiveForIntrinsicHeightMethod == null) {
            setHideSensitiveForIntrinsicHeightMethod = HookRegistry.findMethod(
                rowClass,
                "setHideSensitiveForIntrinsicHeight",
                boolType,
            )
        }
        if (notifyHeightChangedMethod == null && notifyHeightChanged2Method == null) {
            notifyHeightChangedMethod = HookRegistry.findMethod(rowClass, "notifyHeightChanged", boolType)
            notifyHeightChanged2Method = HookRegistry.findMethod(
                rowClass,
                "notifyHeightChanged",
                String::class.java,
                boolType,
            )
        }
    }

    /**
     * Dispatches `ExpandableView.notifyHeightChanged` across both HyperOS 3 (`(boolean)`)
     * and HyperOS 4 (`(String, boolean)`) method signatures.
     */
    internal fun invokeNotifyHeightChanged(row: Any, needsAnimation: Boolean): Boolean {
        val boolType = Boolean::class.javaPrimitiveType!!
        val oneArg = notifyHeightChangedMethod?.takeIf { it.declaringClass.isInstance(row) }
            ?: HookRegistry.findMethod(row.javaClass, "notifyHeightChanged", boolType)
                ?.also { notifyHeightChangedMethod = it }
        if (oneArg != null) {
            return runCatching {
                oneArg.invoke(row, needsAnimation)
                true
            }.getOrDefault(false)
        }
        val twoArg = notifyHeightChanged2Method?.takeIf { it.declaringClass.isInstance(row) }
            ?: HookRegistry.findMethod(row.javaClass, "notifyHeightChanged", String::class.java, boolType)
                ?.also { notifyHeightChanged2Method = it }
        if (twoArg != null) {
            return runCatching {
                twoArg.invoke(row, NOTIFY_HEIGHT_REASON, needsAnimation)
                true
            }.getOrDefault(false)
        }
        return false
    }

    /**
     * Keeps HyperOS 4's `NotificationRowViewModel._shouldShowPublic` reactive flow synchronized
     * with the row's logical visibility state. Safe no-op on HyperOS 3 where no ViewModel exists.
     */
    internal fun syncRowViewModelShouldShowPublic(row: Any, shouldHide: Boolean): Boolean {
        return runCatching {
            val rowClass = row.javaClass
            val getInjector = if (getInjectorProbedClass === rowClass) {
                getInjectorMethod
            } else {
                HookRegistry.findMethod(rowClass, "getInjector").also {
                    getInjectorMethod = it
                    getInjectorProbedClass = rowClass
                }
            } ?: return@runCatching false
            val injector = getInjector.invoke(row) ?: return@runCatching false
            val viewModel = HookRegistry.getFieldValue(injector, "viewModel") ?: return@runCatching false
            val flow = HookRegistry.getFieldValue(viewModel, "_shouldShowPublic") ?: return@runCatching false
            val setValue = setStateFlowValueMethod?.takeIf { it.declaringClass.isInstance(flow) }
                ?: HookRegistry.findMethod(flow.javaClass, "setValue", Any::class.java)
                    ?.also { setStateFlowValueMethod = it }
                ?: HookRegistry.findMethodByArity(flow.javaClass, "setValue", 1)
                    ?.also { setStateFlowValueMethod = it }
                ?: return@runCatching false
            setValue.invoke(flow, java.lang.Boolean.valueOf(shouldHide))
            true
        }.getOrDefault(false)
    }

    private const val NOTIFY_HEIGHT_REASON = "HyperAntiPeep.RevealAnim"
}
