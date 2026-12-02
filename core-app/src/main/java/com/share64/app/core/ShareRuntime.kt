package com.share64.app.core

import android.net.Uri
import com.share64.network.Share64Node
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-wide handle to the running node. [ShareService] owns the node; UIs observe it here
 * and keep working while it starts, restarts or stops.
 */
object ShareRuntime {
    private val _node = MutableStateFlow<Share64Node?>(null)
    val node: StateFlow<Share64Node?> = _node.asStateFlow()

    private val _webBusy = MutableStateFlow(false)
    /** True while this app is downloading a "share with anyone" session (keeps the service and wake locks alive). */
    val webBusy: StateFlow<Boolean> = _webBusy.asStateFlow()

    fun setWebBusy(busy: Boolean) {
        _webBusy.value = busy
    }

    private val _uiVisible = MutableStateFlow(false)
    /** True while an Activity of the app is started. Drives notification and auto-stop policy. */
    val uiVisible: StateFlow<Boolean> = _uiVisible.asStateFlow()

    private val _received = MutableStateFlow<Map<Long, Uri>>(emptyMap())
    /** Transfer id -> content Uri of the finished file (only when it was exported to public storage). */
    val receivedUris: StateFlow<Map<Long, Uri>> = _received.asStateFlow()

    private val _locations = MutableStateFlow<Map<Long, String>>(emptyMap())
    /** Transfer id -> where the finished file was saved, e.g. "Downloads/SHARE64". */
    val receivedLocations: StateFlow<Map<Long, String>> = _locations.asStateFlow()

    private val _notes = MutableStateFlow<List<ReceivedNote>>(emptyList())
    /** Texts and links received from other devices, newest first, until dismissed. */
    val notes: StateFlow<List<ReceivedNote>> = _notes.asStateFlow()

    private var noteStore: NoteStore? = null

    /** Loads texts that arrived earlier and keeps new ones on disk until dismissed. Safe to call repeatedly. */
    @Synchronized
    fun initNotes(context: android.content.Context) {
        if (noteStore != null) return
        val store = NoteStore(java.io.File(context.applicationContext.noBackupFilesDir, "notes"))
        store.prune(MAX_NOTES)
        noteStore = store
        _notes.value = store.load()
    }

    @Synchronized
    internal fun addNote(note: ReceivedNote) {
        val next = (listOf(note) + _notes.value.filter { n -> n.id != note.id })
        _notes.value = next.take(MAX_NOTES)
        noteStore?.save(note)
        next.drop(MAX_NOTES).forEach { noteStore?.delete(it.id) }
    }

    @Synchronized
    fun dismissNote(id: Long) {
        _notes.value = _notes.value.filterNot { it.id == id }
        noteStore?.delete(id)
    }

    internal fun setNode(node: Share64Node?) { _node.value = node }

    fun setUiVisible(visible: Boolean) { _uiVisible.value = visible }

    private const val MAX_NOTES = 20

    /** [uri] is null when the file stayed in app storage. */
    internal fun markReceived(transferId: Long, uri: Uri?, location: String) {
        if (uri != null) _received.update { it + (transferId to uri) }
        _locations.update { it + (transferId to location) }
    }
}
