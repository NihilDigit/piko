package dev.piko.ui.screens.player

import android.os.Build
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidGpuCompatTest {

    @Test
    fun defaultsOnForMaliOnAndroid10AndBelow() {
        assertTrue(
            AndroidGpuCompat.shouldDefaultEnableRenderCompat(
                sdkInt = Build.VERSION_CODES.Q,
                glRenderer = "Mali-G76",
            ),
        )
        assertTrue(
            AndroidGpuCompat.shouldDefaultEnableRenderCompat(
                sdkInt = Build.VERSION_CODES.Q,
                glRenderer = "Mali-G76 MP10",
            ),
        )
        assertTrue(
            AndroidGpuCompat.shouldDefaultEnableRenderCompat(
                sdkInt = Build.VERSION_CODES.P,
                glRenderer = "Mali-G72",
            ),
        )
    }

    @Test
    fun defaultsOffForNonMaliOrAndroid11Plus() {
        assertFalse(
            AndroidGpuCompat.shouldDefaultEnableRenderCompat(
                sdkInt = Build.VERSION_CODES.Q,
                glRenderer = "Adreno (TM) 640",
            ),
        )
        assertFalse(
            AndroidGpuCompat.shouldDefaultEnableRenderCompat(
                sdkInt = Build.VERSION_CODES.Q,
                glRenderer = "PowerVR Rogue GE8320",
            ),
        )
        assertFalse(
            AndroidGpuCompat.shouldDefaultEnableRenderCompat(
                sdkInt = Build.VERSION_CODES.Q,
                glRenderer = null,
            ),
        )
        assertFalse(
            AndroidGpuCompat.shouldDefaultEnableRenderCompat(
                sdkInt = Build.VERSION_CODES.R,
                glRenderer = "Mali-G76",
            ),
        )
        assertFalse(
            AndroidGpuCompat.shouldDefaultEnableRenderCompat(
                sdkInt = 34,
                glRenderer = "Mali-G715",
            ),
        )
    }
}
