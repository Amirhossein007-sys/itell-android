package com.itellios.gateway

/**
 * 4-bit IMA-ADPCM + 16 kHz <-> 8 kHz resampler.
 * Bit-exact port of ItellImaAdpcm in the iOS client (AppDelegate.swift).
 * Frame format: [predictor int16 LE][stepIndex u8][sampleCount u8][nibbles...], low nibble first.
 */
object ImaAdpcm {
    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )
    private val INDEX_TABLE = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8)

    fun downsample16kTo8k(pcm: ByteArray): ShortArray {
        val inSamples = pcm.size / 2
        val outCount = inSamples / 2
        if (outCount <= 0) return ShortArray(0)
        val out = ShortArray(outCount)
        for (i in 0 until outCount) {
            val p = i * 4
            val s0 = ((pcm[p].toInt() and 0xFF) or (pcm[p + 1].toInt() shl 8)).toShort().toInt()
            val s1 = ((pcm[p + 2].toInt() and 0xFF) or (pcm[p + 3].toInt() shl 8)).toShort().toInt()
            out[i] = ((s0 + s1) / 2).toShort()
        }
        return out
    }

    fun upsample8kTo16k(samples: ShortArray): ByteArray {
        if (samples.isEmpty()) return ByteArray(0)
        val out = ByteArray(samples.size * 4)
        for (i in samples.indices) {
            val cur = samples[i].toInt()
            val next = if (i + 1 < samples.size) samples[i + 1].toInt() else cur
            val mid = (cur + next) / 2
            val p = i * 4
            out[p] = (cur and 0xFF).toByte()
            out[p + 1] = ((cur shr 8) and 0xFF).toByte()
            out[p + 2] = (mid and 0xFF).toByte()
            out[p + 3] = ((mid shr 8) and 0xFF).toByte()
        }
        return out
    }

    fun encode(samples: ShortArray): ByteArray {
        if (samples.isEmpty()) return ByteArray(0)
        var predictor = samples[0].toInt()
        var stepIndex = 0
        val dataSamples = samples.size - 1
        val out = ByteArray(4 + (dataSamples + 1) / 2)
        out[0] = (predictor and 0xFF).toByte()
        out[1] = ((predictor shr 8) and 0xFF).toByte()
        out[2] = 0
        out[3] = (samples.size and 0xFF).toByte()

        var outPos = 4
        var lowNibble = 0
        var hasLow = false
        for (i in 1 until samples.size) {
            val sample = samples[i].toInt()
            var step = STEP_TABLE[stepIndex]
            var diff = sample - predictor
            var nibble = 0
            if (diff < 0) {
                nibble = 8
                diff = -diff
            }
            var delta = step shr 3
            if (diff >= step) {
                nibble = nibble or 4
                diff -= step
                delta += step
            }
            step = step shr 1
            if (diff >= step) {
                nibble = nibble or 2
                diff -= step
                delta += step
            }
            step = step shr 1
            if (diff >= step) {
                nibble = nibble or 1
                delta += step
            }
            predictor = if ((nibble and 8) != 0) predictor - delta else predictor + delta
            predictor = predictor.coerceIn(-32768, 32767)
            stepIndex = (stepIndex + INDEX_TABLE[nibble]).coerceIn(0, 88)

            if (!hasLow) {
                lowNibble = nibble and 0x0F
                hasLow = true
            } else {
                out[outPos] = (((nibble and 0x0F) shl 4) or lowNibble).toByte()
                outPos++
                hasLow = false
            }
        }
        if (hasLow && outPos < out.size) {
            out[outPos] = (lowNibble and 0x0F).toByte()
        }
        return out
    }

    fun decode(encoded: ByteArray): ShortArray {
        if (encoded.size < 4) return ShortArray(0)
        var predictor = ((encoded[0].toInt() and 0xFF) or (encoded[1].toInt() shl 8)).toShort().toInt()
        var stepIndex = (encoded[2].toInt() and 0xFF).coerceIn(0, 88)
        val countHint = encoded[3].toInt() and 0xFF
        val maxSamples = 1 + (encoded.size - 4) * 2
        val target = if (countHint in 2..maxSamples) countHint else maxSamples
        val out = ShortArray(target)
        out[0] = predictor.toShort()

        var outIdx = 1
        for (bIdx in 4 until encoded.size) {
            val byteVal = encoded[bIdx].toInt() and 0xFF
            for (shift in intArrayOf(0, 4)) {
                if (outIdx >= target) break
                val nibble = (byteVal shr shift) and 0x0F
                val step = STEP_TABLE[stepIndex]
                var delta = step shr 3
                if ((nibble and 4) != 0) delta += step
                if ((nibble and 2) != 0) delta += step shr 1
                if ((nibble and 1) != 0) delta += step shr 2
                predictor = if ((nibble and 8) != 0) predictor - delta else predictor + delta
                predictor = predictor.coerceIn(-32768, 32767)
                stepIndex = (stepIndex + INDEX_TABLE[nibble]).coerceIn(0, 88)
                out[outIdx] = predictor.toShort()
                outIdx++
            }
        }
        return out
    }
}
