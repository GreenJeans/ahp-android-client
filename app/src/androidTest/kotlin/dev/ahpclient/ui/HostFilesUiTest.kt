package dev.ahpclient.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ahpclient.app.DirectEntry
import dev.ahpclient.direct.DirectHost
import dev.ahpclient.direct.HostExportCodec
import dev.ahpclient.tunnel.DemoAhpHost
import dev.ahpclient.ui.theme.AhpTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Settings' "Export hosts" and "Import hosts", and the Android files behind them. The system's own screens are not driven here. */
@RunWith(AndroidJUnit4::class)
class HostFilesUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val laptop = DirectHost("direct:11111111-aaaa", "Laptop", "ws://192.168.1.20:9187")
    private val demo = DirectHost("direct:33333333-cccc", DemoAhpHost.NAME, DemoAhpHost.URL)
    private val calls = mutableListOf<String>()

    private inner class FakeFiles(canSave: Boolean = true) : HostFileDriver {
        override val save: (() -> Unit)? = if (canSave) ({ calls += "save" }) else null

        override fun share() { calls += "share" }

        override fun pick() { calls += "pick" }
    }

    private fun show(files: HostFileDriver?, vararg hosts: DirectHost) = rule.setContent {
        AhpTheme { SettingsScreen(onBack = {}, direct = hosts.map { DirectEntry(it, isLastUsed = false) }, hostFiles = files) }
    }

    @Test
    fun exportingSaysTheFileHoldsTokensBeforeAnyFileIsMade() {
        show(FakeFiles(), laptop)

        rule.onNodeWithTag("export_hosts").performScrollTo().performClick()
        rule.onNodeWithText("This file contains host tokens", substring = true).assertIsDisplayed()
        assertTrue(calls.isEmpty())
        rule.onNodeWithTag("export_hosts_cancel").performClick()
        rule.onNodeWithTag("export_hosts_dialog").assertDoesNotExist()
        assertTrue(calls.isEmpty())

        rule.onNodeWithTag("export_hosts").performClick()
        rule.onNodeWithTag("export_hosts_save").performClick()
        rule.onNodeWithTag("export_hosts").performClick()
        rule.onNodeWithTag("export_hosts_share").performClick()
        assertEquals(listOf("save", "share"), calls)
    }

    @Test
    fun aPlatformThatSavesFromItsShareSheetOffersOnlyThat() {
        show(FakeFiles(canSave = false), laptop)

        rule.onNodeWithTag("export_hosts").performScrollTo().performClick()
        rule.onNodeWithTag("export_hosts_save").assertDoesNotExist()
        rule.onNodeWithTag("export_hosts_share").assertIsDisplayed()
    }

    @Test
    fun withOnlyTheDemoHostThereIsNothingToExportButAFileCanBeImported() {
        show(FakeFiles(), demo)

        rule.onNodeWithTag("export_hosts").assertIsNotEnabled()
        rule.onNodeWithTag("import_hosts").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("pick"), calls)
    }

    @Test
    fun withoutFileScreensThereAreNoButtons() {
        show(null, laptop)

        rule.onNodeWithTag("export_hosts").assertDoesNotExist()
        rule.onNodeWithTag("import_hosts").assertDoesNotExist()
    }

    @Test
    fun aSharedFileIsReadableByItsAddressGrantedForReadingAndDroppedOnceOld() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val uri = HostFiles.forSharing(context, "{\"token\":\"ü\"}")
        assertNotNull(uri)
        assertEquals("{\"token\":\"ü\"}", HostFiles.read(context.contentResolver, uri!!))

        val intent = HostFiles.shareIntent(uri)
        assertEquals(uri, intent.clipData?.getItemAt(0)?.uri)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)

        HostFiles.dropOldShared(context)
        assertNotNull(HostFiles.read(context.contentResolver, uri))
        HostFiles.dropOldShared(context, now = System.currentTimeMillis() + 2 * 60 * 60 * 1000L)
        assertNull(HostFiles.read(context.contentResolver, uri))
    }

    @Test
    fun aFileThatIsTooLargeOrNotTextIsNotRead() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "host-files-test")
        try {
            file.writeBytes(ByteArray(HostExportCodec.MAX_BYTES + 1) { 'a'.code.toByte() })
            assertNull(HostFiles.read(context.contentResolver, Uri.fromFile(file)))
            file.writeBytes(byteArrayOf(0xC3.toByte(), 0x28))
            assertNull(HostFiles.read(context.contentResolver, Uri.fromFile(file)))
            assertFalse(HostFiles.write(context.contentResolver, Uri.fromFile(file), null))
            assertTrue(file.exists())
            assertTrue(HostFiles.write(context.contentResolver, Uri.fromFile(file), "short"))
            assertEquals("short", file.readText())
        } finally {
            file.delete()
        }
    }
}
