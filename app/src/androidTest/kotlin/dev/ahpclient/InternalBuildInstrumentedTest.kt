package dev.ahpclient

import android.content.ComponentName
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * This branch is the internal Nexus build (docs/nexus-internal-build.md). It must never be taken for the released Hostline, nor replace it
 * when installed: its own application id, and a launcher label and a Quick Settings tile name that say it is the Nexus build.
 */
@RunWith(AndroidJUnit4::class)
class InternalBuildInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val released = "com.greenjeans.ahpclient"

    @Test
    fun theApplicationIdIsNotTheReleasedOneSoInstallingItNeverReplacesTheReleasedApp() {
        assertEquals("$released.nexus", context.packageName)
        assertNotEquals(released, context.packageName)
    }

    @Test
    fun theLauncherLabelSaysItIsTheNexusBuild() {
        assertEquals("Hostline (Nexus)", context.packageManager.getApplicationLabel(context.applicationInfo).toString())
    }

    @Test
    fun theQuickSettingsTileSaysItIsTheNexusBuildToo() {
        val tile = context.packageManager.getServiceInfo(ComponentName(context.packageName, "dev.ahpclient.monitor.MonitorTileService"), 0)
        assertEquals("Hostline (Nexus)", tile.loadLabel(context.packageManager).toString())
    }
}
