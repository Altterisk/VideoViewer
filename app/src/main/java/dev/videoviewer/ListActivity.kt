package dev.videoviewer

import android.app.RecoverableSecurityException
import android.content.Intent
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.DateFormat
import java.util.Date

/** Shared long-press actions for screens that list videos. */
abstract class ListActivity : AppCompatActivity() {
    protected val prefs by lazy { Prefs(this) }
    private var pendingDelete: Video? = null

    private val deleteRequest = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val v = pendingDelete
        pendingDelete = null
        if (r.resultCode == RESULT_OK && v != null) {
            if (Build.VERSION.SDK_INT == 29) runCatching { contentResolver.delete(v.uri, null, null) }
            onDeleted(v)
        }
    }

    /** Reload the list after a change. */
    abstract fun refresh()

    fun showVideoActions(v: Video) {
        MaterialAlertDialogBuilder(this)
            .setTitle(v.name)
            .setItems(arrayOf(getString(R.string.share), getString(R.string.properties), getString(R.string.delete))) { _, which ->
                when (which) {
                    0 -> share(v)
                    1 -> showProperties(v)
                    2 -> confirmDelete(v)
                }
            }
            .show()
    }

    fun showGroupActions(g: Group) {
        MaterialAlertDialogBuilder(this)
            .setTitle(g.title)
            .setItems(arrayOf(getString(R.string.hide_folder) + " (${g.folder})")) { _, _ ->
                prefs.hiddenFolders = prefs.hiddenFolders + g.videos.map { it.folderId }
                Toast.makeText(this, R.string.folder_hidden, Toast.LENGTH_LONG).show()
                Library.load(this)
                refresh()
            }
            .show()
    }

    private fun share(v: Video) {
        val send = Intent(Intent.ACTION_SEND).setType("video/*")
            .putExtra(Intent.EXTRA_STREAM, v.uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, getString(R.string.share)))
    }

    private fun showProperties(v: Video) {
        val rows = listOfNotNull(
            "Name" to v.name,
            "Folder" to v.path.ifEmpty { v.folder },
            if (v.duration > 0) "Length" to formatTime(v.duration) else null,
            if (v.width > 0) "Resolution" to "${v.width} × ${v.height}" else null,
            if (v.size >= 0) "Size" to Formatter.formatFileSize(this, v.size) else null,
            if (v.dateAdded > 0) "Added" to DateFormat.getDateTimeInstance().format(Date(v.dateAdded * 1000)) else null,
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.properties)
            .setMessage(rows.joinToString("\n\n") { "${it.first}\n${it.second}" })
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun confirmDelete(v: Video) {
        if (DocumentsContract.isDocumentUri(this, v.uri)) {
            // A file from an opened folder or the picker: not in the media library.
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.delete)
                .setMessage("Delete \"${v.name}\" from this device?")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.delete) { _, _ ->
                    if (runCatching { DocumentsContract.deleteDocument(contentResolver, v.uri) }.getOrDefault(false)) onDeleted(v)
                    else Toast.makeText(this, "Could not delete", Toast.LENGTH_SHORT).show()
                }
                .show()
            return
        }
        if (Build.VERSION.SDK_INT >= 30) {
            // The system shows its own confirmation.
            pendingDelete = v
            val pi = MediaStore.createDeleteRequest(contentResolver, listOf(v.uri))
            deleteRequest.launch(IntentSenderRequest.Builder(pi.intentSender).build())
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete)
            .setMessage("Delete \"${v.name}\" from this device?")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                try {
                    contentResolver.delete(v.uri, null, null)
                    onDeleted(v)
                } catch (e: SecurityException) {
                    if (Build.VERSION.SDK_INT >= 29 && e is RecoverableSecurityException) {
                        pendingDelete = v
                        deleteRequest.launch(IntentSenderRequest.Builder(e.userAction.actionIntent.intentSender).build())
                    } else Toast.makeText(this, "Could not delete", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun onDeleted(v: Video) {
        prefs.removeRecent(v.key)
        Library.forget(v.key)
        Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show()
        Library.load(this)
        refresh()
    }
}
