package io.exempale.xmp

import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class SpectrumTest {
    @Test
    fun noSignal() {
        val s = Spectrum(44100)
        repeat(48000) { s.add(0.0) }
        assertNull(s.key())
        assertNull(s.vector())
        assertNull(s.centroid())
    }

    @Test
    fun tone() {
        val s = Spectrum(44100)
        repeat(44100) { s.add(sin(2 * PI * 440 * it / 44100)) }
        assertNull(s.key())
        assertTrue(s.centroid() in 438..442)
        assertEquals(1.0, requireNotNull(similarity(s.vector(), s.vector())), .001)
    }

    @Test
    fun triad() {
        val s = Spectrum(44100)
        val tones = listOf(261.63, 329.63, 392.0)
        repeat(44100) { i -> s.add(tones.sumOf { sin(2 * PI * it * i / 44100) } / 3) }
        assertEquals("C", s.key())
    }
}
