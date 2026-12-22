@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.ahpclient.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import dev.ahpclient.direct.HostExportCodec
import dev.ahpclient.platform.decodeUtf8Strict
import dev.ahpclient.security.toByteArray
import dev.ahpclient.security.toNSData
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSData
import platform.Foundation.NSDataWritingAtomic
import platform.Foundation.NSDataWritingFileProtectionComplete
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.dataWithContentsOfURL
import platform.Foundation.writeToURL
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.popoverPresentationController
import platform.UniformTypeIdentifiers.UTTypeJSON
import platform.UniformTypeIdentifiers.UTTypePlainText
import platform.darwin.NSObject

/** The document picker and the share sheet, for the hosts file. The share sheet has "Save to Files", so there is no separate way to save. */
@Composable
fun rememberHostFileDriver(export: suspend () -> String?, onPicked: (String) -> Unit, onProblem: (String) -> Unit): HostFileDriver? {
    val scope = rememberCoroutineScope()
    val make by rememberUpdatedState(export)
    val picked by rememberUpdatedState(onPicked)
    val problem by rememberUpdatedState(onProblem)
    return remember { IosHostFileDriver(scope, { make() }, { picked(it) }, { problem(it) }) }
}

private class IosHostFileDriver(
    private val scope: CoroutineScope,
    private val export: suspend () -> String?,
    private val onPicked: (String) -> Unit,
    private val onProblem: (String) -> Unit,
) : HostFileDriver {
    override val save: (() -> Unit)? = null

    /** Held here because the picker keeps only a weak reference to its delegate. */
    private val delegate = PickerDelegate(::read)

    override fun share() {
        scope.launch {
            val text = export() ?: return@launch onProblem("The hosts' tokens could not be read, so no file was made.")
            val url = NSURL.fileURLWithPath(NSTemporaryDirectory() + HostExportCodec.FILE_NAME)
            val written = text.encodeToByteArray().toNSData()
                .writeToURL(url, options = NSDataWritingAtomic or NSDataWritingFileProtectionComplete, error = null)
            val screen = topViewController()
            if (!written || screen == null) {
                remove(url)
                return@launch onProblem("The hosts file could not be made.")
            }
            val sheet = UIActivityViewController(activityItems = listOf(url), applicationActivities = null)
            // The file holds tokens in the clear: it goes as soon as the sheet is done with it, whatever was chosen. An activity that closes
            // the sheet but stays open calls this when it ends.
            sheet.completionWithItemsHandler = { _, _, _, _ -> remove(url) }
            // Required on iPadOS, where the sheet is a popover and must have an anchor.
            sheet.popoverPresentationController?.apply {
                sourceView = screen.view
                sourceRect = screen.view.bounds.useContents { CGRectMake(size.width / 2.0, size.height / 2.0, 1.0, 1.0) }
                permittedArrowDirections = 0u
            }
            screen.presentViewController(sheet, animated = true, completion = null)
        }
    }

    override fun pick() {
        // As a copy: the app gets a file of its own to read, and needs no lasting access to the person's.
        val picker = UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeJSON, UTTypePlainText), asCopy = true)
        picker.delegate = delegate
        topViewController()?.presentViewController(picker, animated = true, completion = null)
    }

    private fun read(url: NSURL) {
        val data = NSData.dataWithContentsOfURL(url)
        val text = data?.takeIf { it.length <= HostExportCodec.MAX_BYTES.toULong() }?.let { decodeUtf8Strict(it.toByteArray()) }
        remove(url)
        if (text == null) onProblem("That file could not be read as a hosts file.") else onPicked(text)
    }

    private fun remove(url: NSURL) {
        NSFileManager.defaultManager.removeItemAtURL(url, error = null)
    }
}

private class PickerDelegate(private val onFile: (NSURL) -> Unit) : NSObject(), UIDocumentPickerDelegateProtocol {
    override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
        (didPickDocumentsAtURLs.firstOrNull() as? NSURL)?.let(onFile)
    }
}
