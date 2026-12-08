package io.github.hyperantipeep.xposed.hooks

import io.github.hyperantipeep.data.HyperOsDiagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpringPhysicsAndDiagnosticsTest {

    @Test
    fun springPhysicsRevealHasExactEndpointsAndGentleElasticOvershoot() {
        assertEquals(0f, SpringPhysics.evaluate(0f, isReveal = true), 1e-6f)
        assertEquals(1f, SpringPhysics.evaluate(1f, isReveal = true), 1e-6f)

        var maxVal = 0f
        for (i in 1..99) {
            val v = SpringPhysics.evaluate(i / 100f, isReveal = true)
            if (v > maxVal) maxVal = v
        }
        assertTrue("Expected subtle soft overshoot on reveal (1.01..1.08), got $maxVal", maxVal in 1.01f..1.08f)
    }

    @Test
    fun springPhysicsHideIsSnappierAndBounded() {
        assertEquals(0f, SpringPhysics.evaluate(0f, isReveal = false), 1e-6f)
        assertEquals(1f, SpringPhysics.evaluate(1f, isReveal = false), 1e-6f)
        assertEquals(0f, SpringPhysics.hideTuckImpulse(0f, 0.036f), 1e-6f)
        assertEquals(0f, SpringPhysics.hideTuckImpulse(1f, 0.036f), 1e-6f)
        val peakTuck = SpringPhysics.hideTuckImpulse(0.35f, 0.036f)
        assertTrue("Expected positive tuck impulse mid-collapse, got $peakTuck", peakTuck > 0.015f)
    }

    @Test
    fun hyperOsVersionFormatterExtractsThreePartVersion() {
        assertEquals(
            "HyperOS 3.0.3",
            HyperOsDiagnostics.formatHyperOsDisplayVersion("OS3.0.3.0.VLTCNXM", "OS3.0"),
        )
        assertEquals(
            "HyperOS 4.0.5",
            HyperOsDiagnostics.formatHyperOsDisplayVersion("OS4.0.5.0.XOCCNXM", "OS4.0"),
        )
        assertEquals(
            "HyperOS 2.0.102",
            HyperOsDiagnostics.formatHyperOsDisplayVersion("OS2.0.102.0.VNACNXM", "OS2.0"),
        )
        assertEquals(
            "HyperOS 3.0",
            HyperOsDiagnostics.formatHyperOsDisplayVersion("", "OS3.0"),
        )
    }

    // Mirrors HyperOS 3 ExpandableNotificationRow.notifyHeightChanged(boolean)
    private class FakeOs3Row {
        var called = false
        var lastNeedsAnim: Boolean? = null

        @Suppress("unused")
        fun notifyHeightChanged(needsAnimation: Boolean) {
            called = true
            lastNeedsAnim = needsAnimation
        }
    }

    // Mirrors HyperOS 4 ExpandableView.notifyHeightChanged(String, boolean) + ViewModel state flow
    private class FakeSynchronousStateFlow {
        var current: Any? = null

        @Suppress("unused")
        fun setValue(newValue: Any?) {
            current = newValue
        }
    }

    private class FakeNotificationRowViewModel {
        @Suppress("unused")
        val _shouldShowPublic = FakeSynchronousStateFlow()
    }

    private open class FakeExpandableViewInjector(
        @Suppress("unused") val viewModel: FakeNotificationRowViewModel,
    )

    private class FakeExpandableNotificationRowInjector(
        viewModel: FakeNotificationRowViewModel,
    ) : FakeExpandableViewInjector(viewModel)

    private class FakeOs4Row(private val injector: FakeExpandableNotificationRowInjector) {
        var called = false
        var lastReason: String? = null
        var lastNeedsAnim: Boolean? = null

        @Suppress("unused")
        fun notifyHeightChanged(reason: String, needsAnimation: Boolean) {
            called = true
            lastReason = reason
            lastNeedsAnim = needsAnimation
        }

        @Suppress("unused")
        fun getInjector(): FakeExpandableNotificationRowInjector = injector
    }

    @Test
    fun notifyHeightChangedDispatchesAcrossOs3AndOs4Signatures() {
        val os3 = FakeOs3Row()
        assertTrue(NotificationRevealAnimator.invokeNotifyHeightChanged(os3, needsAnimation = false))
        assertTrue(os3.called)
        assertEquals(false, os3.lastNeedsAnim)

        val vm = FakeNotificationRowViewModel()
        val os4 = FakeOs4Row(FakeExpandableNotificationRowInjector(vm))
        assertTrue(NotificationRevealAnimator.invokeNotifyHeightChanged(os4, needsAnimation = true))
        assertTrue(os4.called)
        assertEquals("HyperAntiPeep.RevealAnim", os4.lastReason)
        assertEquals(true, os4.lastNeedsAnim)
    }

    @Test
    fun syncRowViewModelShouldShowPublicAlignsOs4FlowAndSkipsOs3Safely() {
        val vm = FakeNotificationRowViewModel()
        val os4 = FakeOs4Row(FakeExpandableNotificationRowInjector(vm))
        assertTrue(NotificationRevealAnimator.syncRowViewModelShouldShowPublic(os4, shouldHide = true))
        assertEquals(true, vm._shouldShowPublic.current)
        assertTrue(NotificationRevealAnimator.syncRowViewModelShouldShowPublic(os4, shouldHide = false))
        assertEquals(false, vm._shouldShowPublic.current)

        val os3 = FakeOs3Row()
        assertFalse(NotificationRevealAnimator.syncRowViewModelShouldShowPublic(os3, shouldHide = true))
    }
}
