package dev.minios.ocremote.data.repository

import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileNotFoundException

/** Ordinary download URIs remain read-only even if a recipient requests a writable mode. */
class WorkspaceFileProvider : FileProvider() {
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val store = ExternalEditStore(File(requireNotNull(context).filesDir, "workspace-edits"))
        val edit = if (mode != "r" && uri.pathSegments.firstOrNull() == "workspace_edits")
            store.load().firstOrNull { externalEditWriteAllowed(uri.pathSegments, listOf(it)) } else null
        if (mode != "r" && Binder.getCallingUid() != Process.myUid()) {
            if (edit == null) throw FileNotFoundException("This local copy is read-only")
        }
        if (edit != null) {
            // Mark busy BEFORE open/truncate, and wake deferred synchronization on reliable release.
            val lease = EditWriteHandles.shared.begin(edit.id)
            try {
                return ParcelFileDescriptor.open(store.file(edit), ParcelFileDescriptor.parseMode(mode),
                    Handler(Looper.getMainLooper())) { error ->
                    if (error == null) lease.close() else {
                        dev.minios.ocremote.logging.AppLogger.e("WorkspaceFileProvider",
                            "External editor closed its descriptor with an error", IllegalStateException(error.javaClass.simpleName))
                        lease.closeWithError()
                    }
                }
                    ?: throw FileNotFoundException("Edit copy is unavailable")
            } catch (e: Exception) { lease.closeWithError(); throw e }
        }
        return super.openFile(uri, mode) ?: throw FileNotFoundException("Local copy is unavailable")
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        val edit = ExternalEditStore(File(requireNotNull(context).filesDir, "workspace-edits")).load()
            .firstOrNull { externalEditWriteAllowed(uri.pathSegments, listOf(it)) }
        if (edit == null) return super.delete(uri, selection, selectionArgs)
        val lease = EditWriteHandles.shared.begin(edit.id)
        try { return super.delete(uri, selection, selectionArgs) }
        finally { lease.closeWithError() } // A deletion is not a successfully completed save.
    }
}

internal fun externalEditWriteAllowed(parts: List<String>, edits: List<ExternalEdit>): Boolean =
    parts.size == 3 && parts[0] == "workspace_edits" && edits.any { it.id == parts[1] && it.name == parts[2] }
