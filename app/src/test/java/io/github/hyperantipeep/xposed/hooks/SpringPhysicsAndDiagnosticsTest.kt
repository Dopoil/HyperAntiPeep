package io.github.hyperantipeep.xposed.hooks

import io.github.hyperantipeep.data.HyperOsDiagnostics
import org.junit.Assert.assertEquals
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
            "HyperOS 2.0.102",
            HyperOsDiagnostics.formatHyperOsDisplayVersion("OS2.0.102.0.VNACNXM", "OS2.0"),
        )
        assertEquals(
            "HyperOS 3.0",
            HyperOsDiagnostics.formatHyperOsDisplayVersion("", "OS3.0"),
        )
    }
}
