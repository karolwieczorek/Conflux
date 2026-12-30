package hypnagogia.conflux.quest

import org.junit.Assert.assertEquals
import org.junit.Test

class PanelSizeTest {

    private fun check(widthPx: Int, heightPx: Int, widthM: Float, heightM: Float, setting: Float = 1.6f) {
        val size = PanelSize.of(setting, heightPx.toFloat() / widthPx)
        assertEquals("width of ${widthPx}x$heightPx", widthM, size.width, 0.001f)
        assertEquals("height of ${widthPx}x$heightPx", heightM, size.height, 0.001f)
    }

    @Test
    fun aMonitorKeepsTheWidthOfTheSettings() {
        check(1920, 1080, 1.6f, 0.9f)
        check(1680, 1050, 1.6f, 1.0f)
        check(3440, 1440, 1.6f, 0.670f)
        check(1920, 1080, 2.4f, 1.35f, setting = 2.4f)
        check(1000, 1000, 1.6f, 1.6f)
    }

    @Test
    fun anUprightScreenIsAsTallAsAWideMonitor() {
        check(1080, 2400, 0.405f, 0.9f)
        // The same phone on its side is a wide screen like any other.
        check(2400, 1080, 1.6f, 0.72f)
        // A monitor that was turned by a quarter.
        check(1080, 1920, 0.506f, 0.9f)
        check(1080, 2400, 0.6075f, 1.35f, setting = 2.4f)
    }
}
