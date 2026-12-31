package com.gw7.netbridge.health.measure

import kotlin.math.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class WellnessSignalTest {
    @Test fun variabilityUsesSampleDeviationAndSuccessivePairs() {
        val v=Intervals.analyze(List(60){ if (it%2==0) 950 else 1050 })!!
        assertEquals(sqrt(150_000.0/59),v.sdnnMs,.00001)
        assertEquals(100.0,v.rmssdMs,.00001)
    }
    @Test fun outlierAndMissingSamplesDoNotBridgeDifferences() {
        val v=Intervals.analyze(List(30){950} + listOf(null,1990) + List(30){1050})!!
        assertEquals(0.0,v.rmssdMs,.00001)
        assertNull(Intervals.analyze(List(10){1000}))
        // Clean 32-beat sub-window after a long noisy start is now recovered.
        val recovered = Intervals.analyze(List(40){null} + List(32){1000})!!
        assertEquals(0.0, recovered.rmssdMs, .00001)
        // Too few clean beats (<24) or alternating nulls (<60% clean) must still return null.
        assertNull(Intervals.analyze(List(40){null} + List(23){1000}))
        assertNull(Intervals.analyze(List(30){ if (it % 2 == 0) 1000 else null }))
    }
    @Test fun watch7OpticalSessionWithBriefAccuracyBlipsStillComputesHrv() {
        // ~60 s at ~75 bpm with 2 brief 2-3 s optical blips (~75% clean coverage, >=30 s good IBIs)
        val clean1 = List(18) { if (it % 2 == 0) 790 else 810 }
        val blip1 = List(3) { null }
        val clean2 = List(18) { if (it % 2 == 0) 795 else 805 }
        val blip2 = List(3) { null }
        val clean3 = List(18) { if (it % 2 == 0) 785 else 815 }
        val summary = Intervals.analyze(clean1 + blip1 + clean2 + blip2 + clean3)
        assertNotNull(summary)
        assertTrue(summary!!.rmssdMs > 0.0 && summary.sdnnMs > 0.0)
    }
    @Test fun cleanSubWindowSurvivesLongNoisyBurstsAtStartAndEnd() {
        // 18 s noisy start + 30 clean beats (~24 s) + 15 s noisy end: whole list < 60% clean,
        // but sub-window satisfies >=24 beats, >=60% clean, >=20 s, >=12 pairs.
        val noisyStart = List(18) { null }
        val clean = List(30) { if (it % 2 == 0) 790 else 810 }
        val noisyEnd = List(15) { null }
        val summary = Intervals.analyze(noisyStart + clean + noisyEnd)
        assertNotNull(summary)
        assertEquals(20.0, summary!!.rmssdMs, 0.01)
        // Genuinely poor capture (< 24 clean beats) must still return null.
        assertNull(Intervals.analyze(noisyStart + List(20) { 800 } + noisyEnd))
    }
    @Test fun segmentedWatch7CaptureWithBriefOpticalDipRecoversHonestlyWithoutBridgingGaps() {
        // Two 20-beat clean segments separated by a 16-beat optical hiccup (< 24 in any single segment,
        // 40 clean beats / 38 honest pairs total, >= 45% clean ratio across active span).
        val seg1 = List(20) { if (it % 2 == 0) 790 else 810 }
        val blip = List(16) { null }
        val seg2 = List(20) { if (it % 2 == 0) 800 else 820 }
        val summary = Intervals.analyze(seg1 + blip + seg2)
        assertNotNull(summary)
        // Differences are strictly +/-20 ms within each segment, never bridged across null.
        assertEquals(20.0, summary!!.rmssdMs, 0.01)
        // Too few honest pairs (< 16) when fragmented every 2 beats must still return null.
        val fragmented = List(12) { listOf(800, 810, null, null) }.flatten()
        assertNull(Intervals.analyze(fragmented))
    }
    private fun trace(inverted:Boolean=false,mains:Boolean=true):List<EcgTrace.Point> = List(16_000) { i ->
        val t=i/500.0
        val pulse=exp(-((t%1.0-.5)/.024).pow(2))
        val interference=if(mains) .15*sin(2*PI*50*t)+.15*sin(2*PI*60*t) else 0.0
        EcgTrace.Point(i*2L,1.0+.10*sin(2*PI*.3*t)+(if(inverted) -pulse else pulse)+interference,true)
    }
    @Test fun syntheticTraceRetainsThirtySecondsAndPolarity() {
        for (invert in listOf(false,true)) {
            val result=EcgTrace.process(trace(invert),500)!!
            assertEquals(15_000,result.littleEndianMicrovolts.size)
            assertEquals(2_000L,result.startMs)
            assertTrue(result.peakCount in 29..31)
            val bb=ByteBuffer.wrap(result.littleEndianMicrovolts).order(ByteOrder.LITTLE_ENDIAN)
            assertTrue(if(invert) bb.getShort(250)<-750 else bb.getShort(250)>750)
        }
    }
    @Test fun dcOffsetsAreRemovedBeforeResidualValidation() {
        for (offset in listOf(-40.0,40.0)) {
            val result = EcgTrace.process(trace().map { it.copy(mv = it.mv + offset) },500)
            assertNotNull(result)
            assertEquals(15000,result!!.littleEndianMicrovolts.size)
        }
    }
    @Test fun mainsSuppressedWithoutShiftingPeakTime() {
        fun floats(noisy:Boolean, config: EcgFilterConfig):List<Double> {
            val b=ByteBuffer.wrap(EcgTrace.process(trace(mains=noisy),500, config=config)!!.littleEndianMicrovolts).order(ByteOrder.LITTLE_ENDIAN)
            return List(b.remaining()/2){b.short.toDouble()}
        }
        val dualConfig = EcgFilterConfig(notchHz = 50, notchQ = 30.0, alsoNotchOtherMains = true)
        val clean=floats(false, dualConfig); val noisy=floats(true, dualConfig)
        val inner=250 until clean.size-250
        assertTrue(sqrt(inner.sumOf { (clean[it]-noisy[it]).pow(2) }/inner.count())<10)
        assertEquals(125,(100..150).maxByOrNull{noisy[it]}!!)
        // Verify single configurable 50 Hz and 60 Hz Q=30 notches independently.
        for (hz in listOf(50, 60)) {
            val single = List(16_000) { i ->
                val t = i / 500.0
                val pulse = exp(-((t % 1.0 - 0.5) / 0.024).pow(2))
                EcgTrace.Point(i * 2L, 1.0 + 0.10 * sin(2 * PI * 0.3 * t) + pulse + 0.15 * sin(2 * PI * hz * t), true)
            }
            val cfg = EcgFilterConfig(notchHz = hz, notchQ = 30.0)
            val ref = floats(false, cfg)
            val bb = ByteBuffer.wrap(EcgTrace.process(single, 500, config = cfg)!!.littleEndianMicrovolts).order(ByteOrder.LITTLE_ENDIAN)
            val out = List(bb.remaining() / 2) { bb.short.toDouble() }
            val rmse = sqrt(inner.sumOf { (ref[it] - out[it]).pow(2) } / inner.count())
            assertTrue("expected <10 uV RMSE for ${hz}Hz notch, got $rmse", rmse < 10.0)
            assertEquals(125, (100..150).maxByOrNull { out[it] }!!)
        }
    }

    private fun decodeMicrovolts(bytes: ByteArray): DoubleArray {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return DoubleArray(bb.remaining() / 2) { bb.short.toDouble() }
    }

    private fun syntheticPQRSTBeat(phaseSec: Double): Double {
        fun gauss(center: Double, sigma: Double, amp: Double) =
            amp * exp(-((phaseSec - center) / sigma).pow(2))
        // Realistic single-lead morphology (60 bpm = 1.0 s cycle, ~75 ms QRS): P, Q, R, S, T waves.
        return gauss(0.32, 0.025, 0.12) +
            gauss(0.47, 0.010, -0.15) +
            gauss(0.50, 0.016, 1.20) +
            gauss(0.53, 0.011, -0.25) +
            gauss(0.74, 0.045, 0.30)
    }

    @Test fun zeroPhase250HzPipelinePreservesMorphologyImprovesSnrAndRejectsNoisyBurst() {
        val fs = 250
        val totalSec = 28 // 2s leading trim + 25s retained + 1s trailing trim
        val totalSamples = totalSec * fs
        val rng = java.util.Random(42L)
        val cleanFull = DoubleArray(totalSamples) { i -> syntheticPQRSTBeat((i % fs) / fs.toDouble()) }
        val noiseFull = DoubleArray(totalSamples) { i ->
            val t = i / fs.toDouble()
            0.35 * sin(2 * PI * 0.2 * t) +
                0.20 * sin(2 * PI * 50.0 * t) +
                0.03 * rng.nextGaussian()
        }
        val noisyPoints = List(totalSamples) { i ->
            EcgTrace.Point(i * 4L, cleanFull[i] + noiseFull[i], true)
        }
        val cleanPoints = List(totalSamples) { i ->
            EcgTrace.Point(i * 4L, cleanFull[i], true)
        }
        val cfg = EcgFilterConfig(notchHz = 50, notchQ = 30.0, highPassHz = 0.5, lowPassHz = 35.0, trimStartMs = 2_000, trimEndMs = 1_000)
        val resNoisy = EcgTrace.process(noisyPoints, fs, retainedSeconds = 25, config = cfg)!!
        val resClean = EcgTrace.process(cleanPoints, fs, retainedSeconds = 25, config = cfg)!!
        assertEquals(25 * fs * 2, resNoisy.littleEndianMicrovolts.size)
        assertEquals(2_000L, resNoisy.startMs)
        assertEquals(25, resNoisy.durationSec)
        assertEquals(0, resNoisy.noisyWindows)
        assertEquals(1.0, resNoisy.cleanWindowFraction, 1e-6)
        assertNotNull(resNoisy.bpm)
        assertEquals(60.0, resNoisy.bpm!!, 1.5)

        val outUv = decodeMicrovolts(resNoisy.littleEndianMicrovolts)
        val refUv = decodeMicrovolts(resClean.littleEndianMicrovolts)
        val retainedCleanUv = DoubleArray(25 * fs) { i -> cleanFull[2 * fs + i] * 1000.0 }
        val retainedNoisyUv = DoubleArray(25 * fs) { i -> noisyPoints[2 * fs + i].mv * 1000.0 }

        // 1) SNR improves substantially (>= +12 dB)
        fun snrDb(sig: DoubleArray, obs: DoubleArray): Double {
            var s = 0.0; var e = 0.0
            for (i in sig.indices) {
                s += sig[i] * sig[i]
                val d = obs[i] - sig[i]
                e += d * d
            }
            return 10.0 * log10(s / e)
        }
        val inSnr = snrDb(retainedCleanUv, retainedNoisyUv)
        val outSnr = snrDb(refUv, outUv)
        assertTrue("expected SNR gain >= 12 dB (in=$inSnr, out=$outSnr)", outSnr - inSnr >= 12.0)

        // 2) R-peak phase shift == 0 samples and amplitude attenuation <= 10%
        val idealR = 125 // 0.50 s inside each 1 s cycle
        val peakIdx = (90..160).maxByOrNull { outUv[it + 5 * fs] }!!
        assertEquals("R-peak phase shift must be 0 samples", idealR, peakIdx)
        val idealAmp = retainedCleanUv[5 * fs + idealR] - retainedCleanUv.sliceArray(5 * fs until 6 * fs).average()
        val filteredAmp = outUv[5 * fs + peakIdx]
        val attenuation = (idealAmp - filteredAmp) / idealAmp
        assertTrue("expected R-peak attenuation <= 10%, got ${attenuation * 100}%", attenuation <= 0.10 && attenuation >= -0.05)

        // 3) No edge spikes at start/end of retained 25s trace
        val startMax = (0 until 50).maxOf { abs(outUv[it]) }
        val endMax = (outUv.size - 50 until outUv.size).maxOf { abs(outUv[it]) }
        assertTrue("edge spike at start: $startMax uV", startMax < 250.0)
        assertTrue("edge spike at end: $endMax uV", endMax < 250.0)

        // 4) Clean isoelectric baseline between T-wave and next P-wave (0.90..0.98 s -> quiet segment)
        // Measure residual drift/noise relative to the filtered clean reference (since 0.5 Hz HP removes the beat's ~53 uV DC mean).
        var errSum = 0.0; var errSq = 0.0; var baseCount = 0
        val perBeatQuietMeans = mutableListOf<Double>()
        for (sec in 2 until 22) {
            var beatQuiet = 0.0
            for (k in 225 until 245) {
                val diff = outUv[sec * fs + k] - refUv[sec * fs + k]
                errSum += diff; errSq += diff * diff; baseCount++
                beatQuiet += outUv[sec * fs + k]
            }
            perBeatQuietMeans += beatQuiet / 20.0
        }
        val baseMeanErr = errSum / baseCount
        val baseRmsErr = sqrt(errSq / baseCount)
        val quietSpread = perBeatQuietMeans.max() - perBeatQuietMeans.min()
        assertTrue("baseline wander mean error too high: $baseMeanErr uV", abs(baseMeanErr) < 15.0)
        assertTrue("baseline noise RMS error too high: $baseRmsErr uV", baseRmsErr < 35.0)
        assertTrue("baseline wander across beats too high: $quietSpread uV", quietSpread < 45.0)

        // 5) Noisy 1s burst window is flagged and excluded from BPM calculation
        val burstPoints = noisyPoints.toMutableList()
        for (k in 0 until fs) {
            val idx = (12 * fs) + k // retained second 10
            val burst = 1.8 * sin(2 * PI * 18.0 * (k / fs.toDouble()))
            burstPoints[idx] = burstPoints[idx].copy(mv = burstPoints[idx].mv + burst)
        }
        val resBurst = EcgTrace.process(burstPoints, fs, retainedSeconds = 25, config = cfg)!!
        assertTrue("expected >=1 noisy window flagged", resBurst.noisyWindows >= 1)
        assertTrue(resBurst.cleanWindowFraction < 1.0)
        assertNotNull(resBurst.bpm)
        assertEquals("BPM must stay near 60 despite noisy 1s burst", 60.0, resBurst.bpm!!, 1.5)
    }

    @Test fun ecgContactCollectorRejectsTrailingArtifactAndRetainsWholeCleanTrace() {
        val clean = EcgContactCollector()
        val bad = EcgContactCollector()
        val lostContact = EcgContactCollector()
        for (i in 0 until 15_000) {
            val t = i / 500.0
            val mv = syntheticPQRSTBeat(t % 1.0).toFloat()
            val point = com.gw7.netbridge.health.ipc.SensorSample(
                com.gw7.netbridge.health.ipc.HealthTrackers.ECG_ON_DEMAND,
                i * 2L,
                listOf(
                    com.gw7.netbridge.health.ipc.SensorValue(floatValue = mv),
                    com.gw7.netbridge.health.ipc.SensorValue(intValue = 0),
                    com.gw7.netbridge.health.ipc.SensorValue(intValue = if (i % 10 == 0) 0 else -1),
                    com.gw7.netbridge.health.ipc.SensorValue(intValue = (i / 10) % 256),
                ),
                source = com.gw7.netbridge.health.ipc.SensorSource.SAMSUNG,
            )
            clean.add(point)
            // Never trim away a late artifact to make an incomplete trace appear valid.
            val lift = if (i >= 14_750) 8.0f else 0.0f
            bad.add(point.copy(values = point.values.toMutableList().also { it[0] = it[0].copy(floatValue = mv + lift) }))
            lostContact.add(if (i == 14_750) point.copy(values = point.values.toMutableList().also {
                it[2] = it[2].copy(intValue = 5)
            }) else point)
        }
        val result = clean.result()!!
        assertEquals(30_000, result.littleEndianMicrovolts.size)
        assertEquals(500, result.sampleRateHz)
        assertEquals(30, result.durationSec)
        assertEquals(0L, result.startMs)
        assertEquals(60.0, result.bpm!!, 2.0)
        assertNull(bad.result())
        assertNull(lostContact.result())

        // Causal live preview filter removes DC cleanly and resets state.
        val live = EcgLiveFilter(250.0)
        repeat(250) { live.process(10.0) }
        assertTrue(abs(live.process(10.0)) < 0.1)
        live.reset()
        assertEquals(0.0, live.process(-5.0), 0.05)
    }
    @Test fun invalidTracesNotExported() {
        val points=trace().toMutableList()
        val p=points[5000]
        for (bad in listOf(p.copy(timeMs=p.timeMs+5),p.copy(contact=false),p.copy(mv=Double.NaN),p.copy(mv=200.0))) {
            points[5000]=bad;assertNull(EcgTrace.process(points,500))
        }
        assertNull(EcgTrace.process(points.drop(1),500))
        assertNull(EcgTrace.process(points,333))
        assertNull(EcgTrace.process(List(8_000){EcgTrace.Point(4L*it,.1,true)},250))
    }
    @Test fun ecgContactCarriesAcrossBatchesAndSequenceWrap() {
        fun sample(index: Int, lead: Int, seq: Int) = com.gw7.netbridge.health.ipc.SensorSample(
            com.gw7.netbridge.health.ipc.HealthTrackers.ECG_ON_DEMAND,index*2L,
            listOf(com.gw7.netbridge.health.ipc.SensorValue(floatValue=exp(-((index % 500 / 500.0 - .5) / .024).pow(2)).toFloat()),
                com.gw7.netbridge.health.ipc.SensorValue(intValue=0),com.gw7.netbridge.health.ipc.SensorValue(intValue=lead),
                com.gw7.netbridge.health.ipc.SensorValue(intValue=seq)), com.gw7.netbridge.health.ipc.SensorSource.SAMSUNG)
        val good = EcgContactCollector()
        val gap = EcgContactCollector()
        for (index in 0 until 15_000) {
            val point = sample(index,if(index%10==0) 0 else -1,(250+index/10)%256)
            good.add(point)
            if(index !in 7000..7009) gap.add(point)
        }
        assertEquals(30_000,good.result()!!.littleEndianMicrovolts.size)
        assertEquals(0L,good.result()!!.startMs)
        assertNull(gap.result())
        val packet = EcgContactCollector()
        for (i in 0 until 15_000) {
            if (i in 7000..7009) continue
            val first = i % 10 == 0
            val point = sample(i, if (first) 0 else -1, if (first) i/10%256 else -1)
            val sentinel = com.gw7.netbridge.health.ipc.SensorValue(floatValue = -1f)
            packet.add(point.copy(timestampMs = i/10*20L, values = point.values + listOf(sentinel, sentinel)))
        }
        assertNull(packet.result())
        packet.add(sample(15_000,5,0))
        assertNull(packet.result())
        val unknown = EcgContactCollector()
        for (index in 0 until 15_000) unknown.add(sample(index,-1,0))
        assertNull(unknown.result())
    }
    @Test fun cadenceSuppressesResetsAndGaps() {
        val c=RunCadence()
        assertNull(c.add(100,1_000));assertNull(c.add(110,5_000))
        assertEquals(120.0,c.add(120,11_000)!!,0.0)
        assertNull(c.add(2,12_000));assertNull(c.add(2,12_000))
        assertNull(c.add(202,160_000))
    }
}
