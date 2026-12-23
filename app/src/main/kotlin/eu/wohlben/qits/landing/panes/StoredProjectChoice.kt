package eu.wohlben.qits.landing.panes

import android.content.SharedPreferences
import androidx.core.content.edit

/** The chosen project in the app's preferences: a slug, nothing secret. */
class StoredProjectChoice(private val preferences: SharedPreferences) : ProjectChoice {
    override var slug: String?
        get() = preferences.getString(KEY, null)
        set(value) = preferences.edit { putString(KEY, value) }

    private companion object {
        const val KEY = "project"
    }
}
