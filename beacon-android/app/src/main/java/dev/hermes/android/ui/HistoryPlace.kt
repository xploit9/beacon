package dev.hermes.android.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

internal class HistoryRename(val id: String, val profile: String, val title: String, text: String = title, selection: TextRange = TextRange(text.length)) {
    val field = mutableStateOf(TextFieldValue(text, selection))
    fun saved() = field.value.let { arrayListOf(id, profile, title, it.text, it.selection.start, it.selection.end) }
}

/** Where somebody is in one profile's chat list. The home page and the unfolded phone's list both read it, so a fold keeps the place. */
internal class HistoryPlace(query: String = "", saved: List<*> = emptyList<Any?>()) {
    val search = mutableStateOf(saved.getOrNull(0) as? String ?: query)
    val searchExpanded = mutableStateOf(saved.getOrNull(1) as? Boolean ?: query.isNotBlank())
    val archived = mutableStateOf(saved.getOrNull(2) == true)
    val allProfiles = mutableStateOf(saved.getOrNull(3) == true)
    val view = mutableStateOf(saved.getOrNull(4) as? HistoryView ?: HistoryView.All)
    val unreadOnly = mutableStateOf(saved.getOrNull(5) == true)
    val folderProfile = mutableStateOf(saved.getOrNull(6) as? String ?: "")
    val jobsFolder = mutableStateOf(saved.getOrNull(7) == true)
    val calendarOpen = mutableStateOf(saved.getOrNull(8) == true)
    val pickedDay = mutableStateOf(saved.getOrNull(9) as? Long)
    private var list = LazyListState(saved.getOrNull(10) as? Int ?: 0, saved.getOrNull(11) as? Int ?: 0)

    val openGroups = mutableStateOf((saved.getOrNull(12) as? List<*>)?.filterIsInstance<String>().orEmpty())
    val picked = mutableStateOf((saved.getOrNull(13) as? List<*>)?.filterIsInstance<String>()?.toSet())
    val renaming = mutableStateOf((saved.getOrNull(14) as? List<*>)?.let {
        HistoryRename(it[0] as String, it[1] as String, it[2] as String, it[3] as String, TextRange(it[4] as Int, it[5] as Int))
    })

    fun endVisit() { renaming.value = null; picked.value = null }

    /** A list of its own at the same place: while the phone folds, the old one and the new one are there together for one step. */
    fun nextList() = LazyListState(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset).also { list = it }

    fun saved(): ArrayList<Any?> = arrayListOf(search.value, searchExpanded.value, archived.value, allProfiles.value, view.value, unreadOnly.value,
        folderProfile.value, jobsFolder.value, calendarOpen.value, pickedDay.value, list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset,
        ArrayList(openGroups.value), picked.value?.let { ArrayList(it) }, renaming.value?.saved())

    companion object {
        /** The places of every profile seen since the start, by its list's key. */
        val AllSaver = Saver<HashMap<String, HistoryPlace>, HashMap<String, ArrayList<Any?>>>(
            save = { all -> all.mapValuesTo(HashMap()) { it.value.saved() } }, restore = { all -> all.mapValuesTo(HashMap()) { HistoryPlace(saved = it.value) } })
    }
}
