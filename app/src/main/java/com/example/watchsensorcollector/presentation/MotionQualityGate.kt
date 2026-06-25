package com.example.watchsensorcollector.presentation
import kotlin.math.sqrt

class MotionQualityGate(
    private val onSevereMotion: () -> Unit
) {
    private data class AccSample(
        val timestampMs: Long,
        val xMs2: Double,
        val yMs2: Double,
        val zMs2: Double
    )

    private var previous: AccSample? = null
    private var secondStartMs: Long = -1L

    private var epochStartMs: Long = -1L
    private val deltaMagnitudes = mutableListOf<Double>()

    private var severeConsecutiveSeconds = 0
    private var severeTotalSeconds = 0
    private var alreadyTriggered = false

    /*
     * 초보자용 시작값입니다.
     * 너무 자주 drop되면 2.5~3.0으로 올리고,
     * 너무 안 drop되면 1.2~1.5로 낮추세요.
     */
    var rmsDeltaThresholdMs2: Double = 6.0
    private val warmupIgnoreMs: Long = 10_000L

    fun reset() {
        previous = null
        secondStartMs = -1L
        epochStartMs = -1L
        deltaMagnitudes.clear()
        severeConsecutiveSeconds = 0
        severeTotalSeconds = 0
        alreadyTriggered = false
    }

    fun onAccelerometerRaw(timestampMs: Long, rawX: Int, rawY: Int, rawZ: Int) {
        if (alreadyTriggered) return

        if (epochStartMs < 0L) {
            epochStartMs = timestampMs
        }

        val sample = AccSample(
            timestampMs = timestampMs,
            xMs2 = rawToMetersPerSecondSquared(rawX),
            yMs2 = rawToMetersPerSecondSquared(rawY),
            zMs2 = rawToMetersPerSecondSquared(rawZ)
        )

        val prev = previous
        previous = sample

        if (prev == null) {
            secondStartMs = timestampMs
            return
        }

        val dx = sample.xMs2 - prev.xMs2
        val dy = sample.yMs2 - prev.yMs2
        val dz = sample.zMs2 - prev.zMs2
        val deltaMagnitude = sqrt(dx * dx + dy * dy + dz * dz)

        if (secondStartMs < 0L) {
            secondStartMs = timestampMs
        }

        if (timestampMs - secondStartMs < 1000L) {
            deltaMagnitudes += deltaMagnitude
            return
        }

        val rms = computeRms(deltaMagnitudes)

        if (timestampMs - epochStartMs < warmupIgnoreMs) {
            return
        }
        val severe = rms > rmsDeltaThresholdMs2

        if (severe) {
            severeConsecutiveSeconds += 1
            severeTotalSeconds += 1
        } else {
            severeConsecutiveSeconds = 0
        }

        deltaMagnitudes.clear()
        deltaMagnitudes += deltaMagnitude
        secondStartMs = timestampMs

        if (severeConsecutiveSeconds >= 15 || severeTotalSeconds >= 60) {
            alreadyTriggered = true
            onSevereMotion()
        }
    }

    private fun computeRms(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        return sqrt(values.sumOf { it * it } / values.size)
    }

    private fun rawToMetersPerSecondSquared(raw: Int): Double {
        return raw * 9.81 / (16383.75 / 4.0)
    }
}