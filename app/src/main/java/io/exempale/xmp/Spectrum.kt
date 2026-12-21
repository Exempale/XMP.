package io.exempale.xmp

import kotlin.math.*

/** Sparse Hann windows. Octave-band power and chroma use the same spectrum. */
class Spectrum(private val rate: Int) {
    private val size = 4096
    private val real = DoubleArray(size)
    private val imag = DoubleArray(size)
    private val bands = DoubleArray(7)
    private val pitch = DoubleArray(12)
    private var offset = 0
    private var total = 0.0
    private var weighted = 0.0

    fun add(value: Double) {
        if (offset < size) real[offset] = value * (.5 - .5 * cos(2 * PI * offset / (size - 1)))
        if (++offset == size) accumulate()
        if (offset >= max(size, rate / 5)) offset = 0
    }

    private fun accumulate() {
        imag.fill(0.0)
        var j = 0
        for (i in 1 until size) {
            var bit = size shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val x = real[i]
                real[i] = real[j]
                real[j] = x
            }
        }
        var len = 2
        while (len <= size) {
            val ca = cos(-2 * PI / len)
            val sa = sin(-2 * PI / len)
            for (base in 0 until size step len) {
                var c = 1.0
                var s = 0.0
                for (i in base until base + len / 2) {
                    val k = i + len / 2
                    val u = real[k] * c - imag[k] * s
                    val v = real[k] * s + imag[k] * c
                    real[k] = real[i] - u
                    imag[k] = imag[i] - v
                    real[i] += u
                    imag[i] += v
                    val next = c * ca - s * sa
                    s = s * ca + c * sa
                    c = next
                }
            }
            len *= 2
        }
        fun power(i: Int) = real[i] * real[i] + imag[i] * imag[i]
        for (i in 1 until size / 2) {
            val hz = i.toDouble() * rate / size
            val p = power(i)
            if (hz < 30 || p < 1e-10) continue
            total += p
            weighted += hz * p
            bands[floor(log2(hz / 63)).toInt().coerceIn(0, 6)] += p
            if (hz in 90.0..2000.0 && p > power(i - 1) && p > power(i + 1)) {
                val a = ln(power(i - 1) + 1e-15)
                val b = ln(p)
                val d = ln(power(i + 1) + 1e-15)
                val freq = hz + .5 * (a - d) / (a - 2 * b + d) * rate / size
                val midi = (69 + 12 * log2(freq / 440.0)).roundToInt()
                pitch[midi % 12] += sqrt(p)
            }
        }
    }

    fun centroid() = if (total > 0) (weighted / total).roundToInt() else null

    fun vector() =
        if (total > 0) bands.joinToString(",") { sqrt(it / total).toFloat().toString() } else null

    fun key(): String? {
        val mass = pitch.sum()
        if (mass <= 0 || pitch.count { it > mass * .07 } < 3) return null
        val notes = listOf("C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B")
        val guesses =
            (0..11)
                .flatMap { i ->
                    listOf(3, 4).map { third ->
                        val a = pitch[i]
                        val b = pitch[(i + third) % 12]
                        val c = pitch[(i + 7) % 12]
                        (notes[i] + if (third == 3) "m" else "") to
                            if (minOf(a, b, c) > mass * .06) (a + b + c) / mass else 0.0
                    }
                }
                .sortedByDescending { it.second }
        return guesses
            .first()
            .takeIf { it.second > .64 && it.second - guesses[1].second > .12 }
            ?.first
    }
}

fun similarity(a: String?, b: String?): Double? {
    if (a == null || b == null) return null
    val left = a.split(",").map { it.toDouble() }
    val right = b.split(",").map { it.toDouble() }
    return left.zip(right).sumOf { it.first * it.second }.coerceIn(0.0, 1.0)
}
