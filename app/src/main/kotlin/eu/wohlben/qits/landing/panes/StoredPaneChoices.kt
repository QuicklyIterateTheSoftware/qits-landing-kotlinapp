package eu.wohlben.qits.landing.panes

import android.content.SharedPreferences
import androidx.core.content.edit
import eu.wohlben.qits.landing.work.WorkFilter

/** The choices in the app's preferences: a slug and a filter's name, nothing secret. */
class StoredPaneChoices(private val preferences: SharedPreferences) : PaneChoices {
    override var slug: String?
        get() = preferences.getString(PROJECT, null)
        set(value) = preferences.edit { putString(PROJECT, value) }

    override var workFilter: WorkFilter
        get() = WorkFilter.of(preferences.getString(WORK_FILTER, null))
        set(value) = preferences.edit { putString(WORK_FILTER, value.name) }

    private companion object {
        const val PROJECT = "project"
        const val WORK_FILTER = "work-filter"
    }
}
