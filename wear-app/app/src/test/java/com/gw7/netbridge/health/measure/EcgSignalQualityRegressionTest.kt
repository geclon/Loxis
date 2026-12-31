package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.sync.HealthWire
import com.gw7.netbridge.health.ipc.SensorValue
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

/** Independent synthetic quality fixtures, not recordings of a person or vendor sensor trace. */
class EcgSignalQualityRegressionTest {
    private val fs = 500
    private val origin = 1_700_000_000_000L
    private fun points(seconds: Int = 30, waveform: (Double) -> Double) =
        List(seconds * fs) { i -> EcgTrace.Point(origin + 2L * i, 146.0 + waveform(i.toDouble() / fs), true) }

    private data class NamedPath(val name: String, val process: (List<EcgTrace.Point>) -> EcgTrace.Result?)
    private val paths = listOf(
        NamedPath("full") { EcgTrace.processFull(it, fs) },
        NamedPath("fallback") { EcgTrace.processQualifiedFallback(it.take(27 * fs), fs) },
        NamedPath("legacy") { EcgTrace.process(it.take(27 * fs), fs, retainedSeconds = 25) }
    )

    private fun sampleUv(result: EcgTrace.Result, i: Int): Int {
        val b = result.littleEndianMicrovolts
        return ((b[2*i].toInt() and 255) or (b[2*i+1].toInt() shl 8)).toShort().toInt()
    }

    private fun verifyRecording(result: EcgTrace.Result) {
        assertTrue(result.sampleRateHz in listOf(250, 500))
        assertEquals(if (result.sampleRateHz == 500) 30 else 25, result.durationSec)
        assertEquals(if (result.sampleRateHz == 500) origin else origin + 2000, result.startMs)
        assertEquals(result.sampleRateHz * result.durationSec * 2, result.littleEndianMicrovolts.size)
        val r = result.record("samsung")
        HealthWire.validate(r)
        assertEquals(result.startMs, r.startMs)
        assertEquals(r.startMs + result.durationSec * 1000L, r.endMs)
    }

    private fun noisyBaseline(t: Double): Double =
        .09 * sin(2 * PI * t) + .012 * sin(2 * PI * 5.7 * t) + .009 * sin(2 * PI * 11.1 * t)

    @Test fun broadStepAndDecayElectrodeArtifactsDoNotBecomeAnEcgOrSixtyBpm() {
        val disturbances = listOf(4.2 to .75, 6.4 to -.48, 12.7 to .60, 17.2 to -.70)
        val signal = points { t ->
            // These deliberately irregular, broad motions have a rapid onset and long decay;
            // the smooth oscillation is interference, not a recurring narrow electrical pulse.
            noisyBaseline(t) + disturbances.sumOf { (at, amp) ->
                val dt = t - at
                if (dt < 0) 0.0 else amp * (1 - exp(-dt / .018)) * exp(-dt / .62)
            }
        }
        for (path in paths.reversed()) {
            val out = path.process(signal)
            assertNull("${path.name} accepted incoherent signal with bpm=${out?.bpm}", out)
        }
    }

    @Test fun smoothPeriodicOscillationAndMultitoneNoiseCannotMasqueradeAsCardiacDeflections() {
        val signals = listOf(
            points { t -> .18 * sin(2 * PI * t) },
            points { t -> .14*sin(2*PI*.8*t) + .026*sin(2*PI*3.8*t) + .02*sin(2*PI*15.1*t) }
        )
        for ((i, signal) in signals.withIndex()) for (path in paths.reversed()) {
            val result = path.process(signal)
            assertNull("${path.name} noise #$i accepted with bpm=${result?.bpm}", result)
        }
    }

    private fun train(times: List<Double>, amplitude: Double, polarity: Double = 1.0) =
        points { t ->
            // Narrow (~40 ms above half height), synthetic polarity-controlled deflection.
            val pulses = times.sumOf { c -> amplitude * polarity * exp(-((t - c) / .024).pow(2)) }
            pulses // Constant calibrated electrode offset applied by points(), no per-trace gain.
        }

    @Test fun regularNarrowDeflectionsRetainTheirCalibratedPolarityAmplitudeAndRate() {
        for ((bpm, amp) in listOf(48.0 to .35, 75.0 to .75, 120.0 to 1.1)) {
            val rr = 60.0 / bpm
            val arrivals = generateSequence(.55) { it + rr }.takeWhile { it < 29.7 }.toList()
            for (path in paths) {
                val positive = requireNotNull(path.process(train(arrivals, amp))) { "${path.name} $bpm bpm rejected" }
                val negative = requireNotNull(path.process(train(arrivals, amp, -.5))) {
                    "${path.name} inverted half-amplitude $bpm bpm rejected"
                }
                verifyRecording(positive)
                verifyRecording(negative)
                assertEquals(bpm, positive.bpm!!, 1.0)
                assertEquals(bpm, negative.bpm!!, 1.0)
                val fsOut = positive.sampleRateHz
                val trim = (positive.startMs - origin) / 1000.0
                val central = arrivals.filter { it - trim in 2.0..(positive.durationSec - 2.0) }
                assertTrue(central.isNotEmpty())
                for (center in central) {
                    val i = ((center - trim) * fsOut).roundToInt()
                    val narrow = i - fsOut/25..i + fsOut/25
                    val peak = narrow.maxByOrNull { sampleUv(positive, it) }!!
                    val expected = amp * 1000.0
                    assertTrue("${path.name}, gain lost", sampleUv(positive, peak) in (expected*.80).roundToInt()..(expected*1.20).roundToInt())
                    assertTrue("peak moved", abs(peak - i) <= 2)
                    assertTrue("sign/gain changed", abs(sampleUv(positive, peak) + 2 * sampleUv(negative, peak)) <= 3)
                    for (k in narrow) assertTrue("voltage altered at $k", abs(sampleUv(positive, k) + 2 * sampleUv(negative, k)) <= 3)
                }
            }
        }
    }

    @Test fun variableMeasuredDeflectionsRetainARealTraceAndActualMedianRate() {
        val gaps = doubleArrayOf(.62, 1.18, .83, .74, 1.32, .95)
        val centers = mutableListOf<Double>()
        var t = .55
        var k = 0
        while (t < 29.55) {
            centers.add(t)
            t += gaps[k++ % gaps.size]
        }
        for (path in paths) {
            val result = requireNotNull(path.process(train(centers, .85))) { "${path.name} discarded measured irregular pulses" }
            verifyRecording(result)
            val trim = (result.startMs - origin) / 1000.0
            val kept = centers.filter { it - trim in .12..(result.durationSec - .12) }
            val rr = kept.zipWithNext { x, y -> y - x }
            fun median(values: List<Double>): Double {
                val ordered = values.sorted()
                return (ordered[(ordered.size - 1)/2] + ordered[ordered.size/2])/2
            }
            val actualIntervals = rr.filter { it in .250..2.0 && it <= 1.55*median(rr) }
            assertTrue(actualIntervals.size >= 10)
            assertTrue(actualIntervals.sum() >= .7*result.durationSec)
            assertEquals("actual median of known recurring deflections", 60.0 / median(actualIntervals),
                requireNotNull(result.bpm), 1.0)
            assertTrue(result.record("samsung").values.containsKey("bpm"))
        }
    }

    @Test fun isolatedSingleSampleSpikesAndPeriodicPlateauEdgesDoNotBecomeFalsePulses() {
        // A 3.8mV isolated impulse is below the previous >4mV glitch jump and 5mV
        // collector adjacent jump cutoffs. Filtering alone must not turn it into QRS-like evidence.
        val impulses = points { t -> if ((t * fs).roundToInt() % fs == fs / 2) 3.8 else .015*sin(2*PI*.3*t) }
        val plateaus = points { t -> if (t % 1.0 in .2.. .45) .55 else 0.0 }
        for (signal in listOf(impulses, plateaus)) for (path in paths) {
            val result = path.process(signal)
            assertNull("${path.name} accepted artifact: bpm=${result?.bpm}", result)
        }
    }

    @Test fun largeArtifactInOtherwiseRegularTraceIsNotSilentlyInterpolatedOrClampedAway() {
        val centers = generateSequence(.5) { it + 1.0 }.take(30).toList()
        val clean = train(centers, 1.0)
        val contaminated = clean.toMutableList().also { signal ->
            // A single 6.5mV outlier outside the synthetic physiological deflection.
            // It must reject the recording, not replace the measured sample.
            val i = 9 * fs + 73
            signal[i] = signal[i].copy(mv = signal[i].mv + 6.5)
        }
        for (path in paths) {
            assertNotNull(path.name, path.process(clean))
            assertNull("${path.name} silently suppressed a real artifact", path.process(contaminated))
        }
    }

    @Test fun finalQualityRejectionIsNotConfusedWithAnIncompleteOrInterruptedCapture() {
        fun collect(n: Int, good: Boolean): EcgContactCollector = EcgContactCollector().also { c ->
            repeat(n) { i ->
                val p = ecgPoint(i)
                if (good) c.add(p)
                else c.add(p.copy(values = p.values.toMutableList().also {
                    it[0] = SensorValue(floatValue = (.18*sin(2*PI*i/500.0)).toFloat())
                }))
            }
        }

        val short = collect(12_490, good = false)
        assertTrue(short.locked)
        assertNull(short.finishAvailable(true))
        assertFalse(short.finalSignalRejected)
        val interrupted = collect(1_000, good = true)
        val broken = ecgPoint(1_000).let { p ->
            p.copy(values = p.values.toMutableList().also { it[2] = SensorValue(intValue = 5) })
        }
        interrupted.add(broken)
        assertNotNull(interrupted.issue)
        assertNull(interrupted.finishAvailable(true))
        assertFalse(interrupted.finalSignalRejected)

        for (n in listOf(13_500, 15_000)) {
            val poor = collect(n, good = false)
            assertTrue(poor.locked)
            assertNull(poor.issue)
            assertNull(poor.finishAvailable(true))
            assertTrue(poor.finalSignalRejected)

            val genuine = collect(n, good = true)
            assertNotNull(genuine.finishAvailable(true))
            assertFalse(genuine.finalSignalRejected)
        }
    }

    @Test fun weakSignalBelowQualityFloorIsNotAutoscaledToAValidResult() {
        val arrivals = generateSequence(.5) { it + 1 }.take(30).toList()
        for (path in paths) assertNull(path.name, path.process(train(arrivals, .025)))
    }
}

