package com.gpssequence.tracker

import com.gpssequence.tracker.map.Fix
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class StillDetectorTest {
    private val detector = StillDetector(180_000L, 30.0, 0.7)
    private val noise = Random(1)

    /** Doda meritve na 1 s; [north] vrne odmik proti severu v metrih. */
    private fun record(seconds: IntRange, speed: Float, acc: Float = 5f, noiseM: Double = 2.0, north: (Int) -> Double) {
        for (s in seconds) {
            detector.add(Fix(s * 1000L, 46.0 + (north(s) + noise.nextGaussian() * noiseM) / 111_320, 14.5, acc, speed))
        }
    }

    @Test fun pausesOnlyAfterWholeWindow() {
        detector.reset(0)
        record(0..100, 0f) { 0.0 }
        assertFalse(detector.isStill(100_000))
        record(101..200, 0f) { 0.0 }
        assertTrue(detector.isStill(200_000))
    }

    @Test fun slowWalkIsNotStill() {
        detector.reset(0)
        record(0..400, 0.5f) { 0.5 * it }
        assertFalse(detector.isStill(400_000))
    }

    @Test fun walkingInCirclesIsNotStill() {
        detector.reset(0)
        record(0..400, 1.2f) { 10 * Math.sin(it / 8.0) }
        assertFalse(detector.isStill(400_000))
    }

    @Test fun motionSensorKeepsGpsOn() {
        detector.reset(0)
        record(0..400, 0f) { 0.0 }
        detector.onMotion(350_000)
        assertFalse(detector.isStill(400_000))
        record(401..540, 0f) { 0.0 }
        assertTrue(detector.isStill(540_000))
    }

    @Test fun indoorNoiseIsStill() {
        detector.reset(0)
        record(0..400, 0f, acc = 45f, noiseM = 25.0) { 0.0 }
        assertTrue(detector.isStill(400_000))
    }

    @Test fun noSignalIsStillUntilMotion() {
        detector.reset(0)
        assertTrue(detector.isStill(200_000))
        detector.onMotion(200_000)
        assertFalse(detector.isStill(300_000))
    }
}
