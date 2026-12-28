package dev.hansholz.beamover.ui.dust

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DustModelTest {
    @Test fun edgesGoFirstAndTheCentreLast() {
        val centre = dissolveField(0.5, 0.5)
        assertTrue(centre in 0.8..1.05)
        for ((x, y) in listOf(0.0 to 0.5, 1.0 to 0.5, 0.5 to 0.0, 0.5 to 1.0, 0.0 to 0.0, 1.0 to 1.0)) {
            assertTrue(dissolveField(x, y) in 0.0..0.25, "($x, $y)")
        }
        assertEquals(centreDistance(0.25, 0.5), centreDistance(0.5, 0.25), 1e-9)
        assertEquals(linearField(0.5, 0.5), 0.93, 1e-9)
    }

    /** Only guards the lines: AGSL does not run on the JVM. */
    @Test fun shaderPaintsNothingOutsideTheCard() {
        val main = DUST_AGSL.substringAfter("half4 main(")
        assertTrue(main.indexOf("coord.x > size.x") in 0..<main.indexOf("content.eval"))
    }

    @Test fun clipShrinksToTheCentre() {
        assertEquals(1.0, clipScale(0.0))
        assertEquals(0.0, clipScale(1.0))
        assertTrue(clipScale(0.3) > clipScale(0.6))
    }

    @Test fun particleCountScalesWithAreaAndIsCapped() {
        assertEquals(DustTier.FULL_CAP, DustParticles.countFor(600f, 120f, DustTier.FULL_CAP))
        assertEquals(DustTier.REDUCED_CAP, DustParticles.countFor(600f, 120f, DustTier.REDUCED_CAP))
        assertEquals(100, DustParticles.countFor(100f, 45f, DustTier.FULL_CAP))
        assertEquals(60, DustParticles.countFor(10f, 10f, DustTier.FULL_CAP))
    }

    @Test fun particlesAreBornWhileTheCardErodes() {
        for (shader in listOf(true, false)) {
            val timing = DustTiming.Drift
            val p = DustParticles.build(300, timing, shader, seed = 7)
            for (i in 0 until p.count) {
                assertTrue(p.spawn[i] >= timing.dissolveStart && p.spawn[i] <= timing.dissolveEnd + 1e-6, "spawn ${p.spawn[i]}")
                assertTrue(p.nx[i] in 0f..1f && p.ny[i] in 0f..1f)
            }
            val edge = (0 until p.count).filter { centreDistance(p.nx[it].toDouble(), p.ny[it].toDouble()) > 0.8 }.map { p.spawn[it] }.average()
            val middle = (0 until p.count).filter { centreDistance(p.nx[it].toDouble(), p.ny[it].toDouble()) < 0.3 }.map { p.spawn[it] }.average()
            assertTrue(edge < middle)
        }
        assertEquals(DustParticles.build(50, DustTiming.Fly, true, 3).spawn.toList(), DustParticles.build(50, DustTiming.Fly, true, 3).spawn.toList())
    }

    @Test fun transparentPixelsTakeTheRowsColor() {
        val p = DustParticles.build(40, DustTiming.Fly, true, 1)
        p.sampleColors { x, _ -> if (x == 0.5f) 0xFF336699.toInt() else 0x00000000 }
        assertTrue(p.color.all { it == 0xFF336699.toInt() })
    }

    @Test fun effectsStayWithinTheSpecsDuration() {
        assertTrue(DustTiming.Fly.total in 0.9..1.4, "fly ${DustTiming.Fly.total}")
        assertTrue(DustTiming.Drift.total in 0.9..1.45, "drift ${DustTiming.Drift.total}")
        assertTrue(DustTiming.Fly.arrival < DustTiming.Fly.total)
    }

    @Test fun arcBulgesUpwardAndEndsAtTheTarget() {
        val c = FloatArray(4)
        arcControls(100f, 300f, 900f, 500f, c)
        val chordY1 = 300f + 200f * 0.25f
        assertTrue(c[1] < chordY1)
        assertEquals(900f, bezier(100f, c[0], c[2], 900f, 1f), 0.01f)
        assertEquals(100f, bezier(100f, c[0], c[2], 900f, 0f), 0.01f)
        arcControls(200f, 100f, 200f, 900f, c)
        assertTrue(c[0] != 200f)
    }

    @Test fun heldItemsKeepTheirPlace() {
        val old = listOf("a", "b", "c", "d")
        assertEquals(listOf("a", "b", "c", "d"), mergeHeld(old, listOf("a", "c", "d"), mapOf("b" to "b")) { it })
        assertEquals(listOf("a", "d"), mergeHeld(old, listOf("a", "d"), emptyMap()) { it })
        assertEquals(listOf("a", "b", "n"), mergeHeld(old, listOf("n"), mapOf("a" to "a", "b" to "b")) { it }.sortedBy { it })
        assertEquals(listOf("a", "b", "n"), mergeHeld(old, listOf("n"), mapOf("a" to "a", "b" to "b")) { it })
    }
}
