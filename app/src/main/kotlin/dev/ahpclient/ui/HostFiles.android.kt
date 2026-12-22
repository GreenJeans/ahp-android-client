package dev.ahpclient.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import dev.ahpclient.direct.HostExportCodec
import dev.ahpclient.platform.decodeUtf8Strict
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Some file providers do not know `.json` and call it plain text or unknown bytes; the codec decides what a hosts file is. */
private val OFFERED_TYPES = arrayOf(HostExportCodec.MIME_TYPE, "text/*", "application/octet-stream")

/** The system document screens (Storage Access Framework, so no storage permission) and the share sheet, for the hosts file. */
@Composable
fun rememberHostFileDriver(export: suspend () -> String?, onPicked: (String) -> Unit, onProblem: (String) -> Unit): HostFileDriver? {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val make by rememberUpdatedState(export)
    val picked by rememberUpdatedState(onPicked)
    val problem by rememberUpdatedState(onProblem)
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(HostExportCodec.MIME_TYPE)) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = make()
            // Not left half written if the screen goes away meanwhile.
            val saved = withContext(NonCancellable + Dispatchers.IO) { HostFiles.write(context.contentResolver, uri, text) }
            if (!saved) problem(if (text == null) TOKENS_UNREADABLE else "The hosts file could not be saved there.")
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            when (val read = withContext(Dispatchers.IO) { HostFiles.read(context.contentResolver, uri) }) {
                null -> problem("That file could not be read as a hosts file.")
                else -> picked(read)
            }
        }
    }
    return remember(context, saver, picker) {
        object : HostFileDriver {
            override val save: () -> Unit = { open { saver.launch(HostExportCodec.FILE_NAME) } }

            override fun share() {
                scope.launch {
                    val text = make() ?: return@launch problem(TOKENS_UNREADABLE)
                    val uri = withContext(Dispatchers.IO) { HostFiles.forSharing(context, text) } ?: return@launch problem("The hosts file could not be made.")
                    open { context.startActivity(Intent.createChooser(HostFiles.shareIntent(uri), "Export hosts")) }
                }
            }

            override fun pick() = open { picker.launch(OFFERED_TYPES) }

            private fun open(screen: () -> Unit) = try {
                screen()
            } catch (_: ActivityNotFoundException) {
                problem("This device has no app for choosing files.")
            }
        }
    }
}

private const val TOKENS_UNREADABLE = "The hosts' tokens could not be read, so no file was made."

/** The reading and writing behind [rememberHostFileDriver]. */
internal object HostFiles {
    /** Also in `res/xml/host_file_paths.xml`, which lets the provider hand out this folder and nothing else. */
    private const val SHARE_FOLDER = "host-export"

    /** How long a shared file may stay in the app's cache: the app that receives it reads it at a time of its own, and never says when. */
    private const val SHARE_KEPT_MS = 60 * 60 * 1000L

    /**
     * Writes [text] to the document the person chose at [uri]. When it cannot (or there is no text) a document left empty is taken away
     * again; one that holds something is not, because the person may have chosen to replace a file they already had.
     */
    fun write(resolver: ContentResolver, uri: Uri, text: String?): Boolean {
        val written = text != null && try {
            resolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) } != null
        } catch (_: Exception) {
            // A provider is another app: what it throws is up to it.
            false
        }
        if (!written) try { if (isEmpty(resolver, uri)) DocumentsContract.deleteDocument(resolver, uri) } catch (_: Exception) {}
        return written
    }

    private fun isEmpty(resolver: ContentResolver, uri: Uri): Boolean =
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { it.moveToFirst() && !it.isNull(0) && it.getLong(0) == 0L } == true

    /** The text at [uri], or null when it cannot be read, is not text, or is larger than any hosts file. */
    fun read(resolver: ContentResolver, uri: Uri): String? {
        val bytes = try {
            resolver.openInputStream(uri)?.use { it.readUpTo(HostExportCodec.MAX_BYTES + 1) }
        } catch (_: Exception) {
            null
        } ?: return null
        return if (bytes.size > HostExportCodec.MAX_BYTES) null else decodeUtf8Strict(bytes)
    }

    /** Puts [text] in the app's private cache and returns an address only the app it is shared with may read, or null when it cannot. */
    fun forSharing(context: Context, text: String): Uri? = try {
        val folder = File(context.cacheDir, SHARE_FOLDER)
        folder.deleteRecursively()
        if (!folder.mkdirs()) throw IOException("no folder")
        val file = File(folder, HostExportCodec.FILE_NAME)
        file.writeText(text)
        FileProvider.getUriForFile(context, "${context.packageName}.hostfiles", file)
    } catch (_: IOException) {
        null
    }

    fun shareIntent(uri: Uri): Intent = Intent(Intent.ACTION_SEND).apply {
        type = HostExportCodec.MIME_TYPE
        putExtra(Intent.EXTRA_STREAM, uri)
        // The chooser passes the read permission on to the app chosen only for an address in the clip data.
        clipData = ClipData.newRawUri(null, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** Removes a shared file once it is old: it holds tokens in the clear. Run when the app comes on screen; the next share replaces it anyway. */
    fun dropOldShared(context: Context, now: Long = System.currentTimeMillis()) {
        val folder = File(context.cacheDir, SHARE_FOLDER)
        val file = File(folder, HostExportCodec.FILE_NAME)
        if (file.exists() && now - file.lastModified() !in 0 until SHARE_KEPT_MS) folder.deleteRecursively()
    }
}
