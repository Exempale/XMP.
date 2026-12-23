package io.exempale.xmp

import org.junit.Assert.assertEquals
import org.junit.Test

class WidgetProgressTest {
    @Test fun pausedSnapshotDoesNotReadUptime() {
        repeat(2) { assertEquals(WidgetProgress(6000, 41), widgetProgress(6000, 144000)) }
    }

    @Test fun cannotRunPastDuration() {
        assertEquals(WidgetProgress(145000, 1000), widgetProgress(149000, 145000))
        assertEquals(WidgetProgress(144000, 1000), widgetProgress(30840000, 144000))
    }

    @Test fun handlesSeekAndMissingDuration() {
        assertEquals(WidgetProgress(0, 0), widgetProgress(-1, 200000))
        assertEquals(WidgetProgress(8000, 0), widgetProgress(8000, 0))
        assertEquals(WidgetProgress(72000, 500), widgetProgress(72000, 144000))
    }
}
